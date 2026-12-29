"""Local operating view. Missing observations never mean zero consumption."""
from __future__ import annotations

from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
import json
import re
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field

from . import store
from .model import CATEGORIES, iso_date

BOOK_TIMEZONE = timezone(timedelta(hours=8))
DAY = timedelta(days=1)


def now_local():
    return datetime.now(BOOK_TIMEZONE)


class DeviceHealth(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    device_id: str = Field(pattern=r"^[a-zA-Z0-9_-]{1,80}$")
    observed_at: int = Field(ge=1, le=253402214399999)
    capture_enabled: bool
    sources: list[Literal["wechat", "alipay", "bank"]] = Field(max_length=3)
    accessibility_granted: bool
    accessibility_connected: bool
    notification_granted: bool
    notification_connected: bool
    notifications_allowed: bool
    exact_alarm_allowed: bool
    last_capture_at: int | None = None
    last_sync_at: int | None = None
    unknown_format_count: int = Field(ge=0, le=2147483647)
    pending_sync_count: int = Field(ge=0, le=2147483647)
    review_count: int = Field(ge=0, le=2147483647)
    light_feedback: bool = False
    checked_today: bool = False
    notification_replies_today: int = Field(default=0, ge=0, le=2147483647)
    reminder_enabled: bool = True
    manual_seconds_today: int = Field(ge=0, le=86400)


def issues(h, received):
    errors = []
    if abs(h.observed_at - received) > 300000:
        errors.append("手机与电脑时间相差超过 5 分钟，请检查时钟。")
    if not h.capture_enabled:
        errors.append("手机自动采集已暂停。")
    missing = [v for k, v in (("wechat", "微信"), ("alipay", "支付宝"), ("bank", "银行卡")) if k not in h.sources]
    if missing:
        errors.append("未启用采集渠道：" + "、".join(missing))
    for granted, connected, name in (
        (h.accessibility_granted, h.accessibility_connected, "支付页面读取"),
        (h.notification_granted, h.notification_connected, "支付通知读取"),
    ):
        if not granted:
            errors.append(name + "权限未开启。")
        elif not connected:
            errors.append(name + "服务未连接。")
    if not h.reminder_enabled:
        errors.append("每日核对提醒已关闭。")
    if not h.notifications_allowed:
        errors.append("手机通知已关闭，可能收不到核对提醒。")
    if not h.exact_alarm_allowed:
        errors.append("未开启准时提醒，系统可能推迟通知。")
    if h.unknown_format_count:
        errors.append(f"有 {h.unknown_format_count} 条未识别格式，请在手机核对。")
    if h.pending_sync_count:
        errors.append(f"有 {h.pending_sync_count} 笔等待同步，电脑账本可能不全。")
    return errors


def observe(conn, h, now):
    received = int(now.timestamp() * 1000)
    day = now.date().isoformat()
    conn.execute("DELETE FROM device_observations WHERE day < ?", ((now.date() - 31 * DAY).isoformat(),))
    conn.execute("""INSERT OR IGNORE INTO device_observations
        (received,day,device,seconds,healthy,payload) VALUES(?,?,?,?,?,?)""",
        (received, day, h.device_id, h.manual_seconds_today, int(not issues(h, received)), h.model_dump_json()))


def operational_health(conn, receiver, now, last_entry):
    today = now.date()
    warnings = []
    samples = defaultdict(list)
    replies = set()
    checked = set()
    latest = conn.execute("SELECT * FROM device_observations ORDER BY received DESC LIMIT 1").fetchone()
    last_seen = None
    h = None
    if receiver == "disabled":
        warnings.append("未启用手机接收，请检查配对或启动选项。")
    elif receiver != "listening":
        warnings.append("手机接收服务不可用，请检查电脑网络地址与端口。")
    if latest:
        h = DeviceHealth.model_validate_json(latest["payload"])
        last_seen = datetime.fromtimestamp(latest["received"] / 1000, BOOK_TIMEZONE)
        if now - last_seen > timedelta(hours=6) or last_seen > now + timedelta(minutes=5):
            warnings.append("手机状态已过期，请检查同网连接、采集服务和设备时间。")
        warnings.extend(issues(h, latest["received"]))
        for r in conn.execute("""SELECT day, received, seconds, healthy, payload FROM device_observations
                            WHERE device=? AND day>=? AND day<=? ORDER BY received""",
                              (latest["device"], (today - DAY * 30).isoformat(), today.isoformat())):
            samples[r["day"]].append(r)
            state = json.loads(r["payload"])
            if state.get("notification_replies_today"):
                replies.add(r["day"])
            if state.get("checked_today"):
                checked.add(r["day"])
    elif receiver == "listening":
        warnings.append("电脑正在等待手机首次报到，采集状态未知。")
    if (not last_entry or last_entry < (today - DAY).isoformat()) and today.isoformat() not in checked:
        warnings.append("最近两天没有账本记录，无法判断是否有消费。")
    if h and (not h.last_capture_at or now.timestamp() * 1000 - h.last_capture_at > 172800000):
        warnings.append("近 48 小时没有采集信号，请核对是否有实际支付。")

    seconds = {d: max(s["seconds"] for s in group) for d, group in samples.items()}
    longest = streak = continuous = 0
    prior = None
    for offset in range(30, 0, -1):
        day = (today - offset * DAY).isoformat()
        group = samples.get(day, [])
        continuous = continuous + 1 if group else 0
        slots = {datetime.fromtimestamp(s["received"] / 1000, BOOK_TIMEZONE).hour // 6 for s in group}
        gaps = [b["received"] - a["received"] for a, b in zip(group, group[1:])]
        good = (len(slots) == 4 and all(s["healthy"] for s in group)
                and max(gaps, default=0) <= 21600000 and seconds[day] == 0 and day not in replies and day not in checked)
        if good:
            streak = streak + 1 if prior and group[0]["received"] - prior <= 21600000 else 1
            prior = group[-1]["received"]
            longest = max(longest, streak)
        else:
            prior = None
            streak = 0
    recent = [v for d, v in seconds.items() if d > (today - DAY * 30).isoformat()]
    return dict(receiver=receiver, last_seen=last_seen.isoformat(timespec="seconds") if last_seen else None,
                last_entry=last_entry, pending=h.review_count if h else None, queued=h.pending_sync_count if h else None,
                observed_days=len(recent), continuous_days=continuous, unattended_days=longest,
                review_seconds=seconds.get(today.isoformat()), over_limit_days=sum(v > 30 for v in recent) if recent else None,
                checked_today=h.checked_today if h and latest["day"] == today.isoformat() else None,
                reply_days=sum(d > (today - DAY * 30).isoformat() for d in replies) if recent else None,
                max_seconds=max(recent, default=None)), warnings


def classify(conn, note, merchant):
    if not merchant:
        return "uncategorized"
    previous = conn.execute("""SELECT DISTINCT category_id FROM transactions
        WHERE type='expense' AND note=? AND category_id!='uncategorized' LIMIT 2""", (note,)).fetchall()
    if len(previous) == 1:
        return previous[0][0]
    for name, pattern in (
        ("transport", "地铁|公交|滴滴出行|铁路客票|12306|停车场|出租车"),
        ("snack_drink", "咖啡|奶茶|茶饮|星巴克|蜜雪冰城"),
        ("meal", "餐饮|饭店|面馆|食堂|餐厅|肯德基|麦当劳|快餐"),
        ("health", "医院|卫生院|药房|药店|诊所"),
        ("housing_comms", "中国移动|中国电信|中国联通|燃气公司|自来水|国家电网"),
        ("entertainment", "电影院|影城|游乐园"),
        ("study_work", "书店|出版社"),
    ):
        if re.search(pattern, merchant):
            return name
    return "uncategorized"


def repeated(rows, today):
    groups = defaultdict(list)
    for row in rows:
        if row["type"] != "expense":
            continue
        label = (row["detail_tag"] or row["note"] or "").strip()
        label = re.sub(r"^(微信|支付宝|银行卡|手机补记)(?: · |$)", "", label).strip()
        if len(label) < 2 or label in {"消费", "付款", "支付", "商户", "未知", "扣款", "转账"}:
            continue
        groups[(label, row["amount_cents"])].append(iso_date(row["occurred_on"]))
    result = []
    for (name, amount), dates in groups.items():
        dates.sort(reverse=True)
        if (today - dates[0]).days > 40:
            continue
        length = 1
        for recent, previous in zip(dates, dates[1:]):
            if not 25 <= (recent - previous).days <= 35:
                break
            length += 1
        if length >= 3:
            result.append(dict(name=name, amount=amount / 100, count=length, last=dates[0].isoformat()))
    return sorted(result, key=lambda x: (-x["amount"], x["name"]))


def snapshots(conn):
    return [dict(date=r["date"], assets=r["assets"] / 100, debt=r["debt"] / 100, available=r["available"] / 100,
                 net_worth=(r["assets"] - r["debt"]) / 100)
            for r in conn.execute("SELECT * FROM wealth_snapshots ORDER BY date DESC")]


def percent(a, b):
    return round(100 * a / b, 2) if a is not None and b else None


def change(a, b):
    return percent(a - b, b) if a is not None and b else None


def operating_report(conn, receiver="listening", now=None):
    now = now or now_local()
    today = now.date()
    monday = today - today.weekday() * DAY
    first = today.replace(day=1)
    last_month = (first - DAY).replace(day=1)
    earlier = (last_month - DAY).replace(day=1)
    rows = [dict(r) for r in conn.execute("""SELECT occurred_on,type,amount_cents,category_id,detail_tag,note,nature
        FROM transactions WHERE system_kind='' AND occurred_on BETWEEN ? AND ? ORDER BY occurred_on""",
        ((today - 180 * DAY).isoformat(), today.isoformat()))]
    last = conn.execute("SELECT MAX(occurred_on) FROM transactions WHERE system_kind='' AND occurred_on<=?",
                        (today.isoformat(),)).fetchone()[0]
    health, alerts = operational_health(conn, receiver, now, last)

    def period(start, stop):
        a, b = start.isoformat(), stop.isoformat()
        picked = [r for r in rows if a <= r["occurred_on"] < b]
        totals = Counter()
        categories = Counter()
        for r in picked:
            totals[r["type"]] += r["amount_cents"]
            if r["type"] == "expense":
                categories[r["category_id"]] += r["amount_cents"]
        return dict(start=a, end=(stop - DAY).isoformat(), record_days=len({r["occurred_on"] for r in picked}),
                    income=totals.get("income"), expense=totals.get("expense"), categories=categories)

    week = period(monday - 7 * DAY, monday)
    prev = [period(monday - i * 7 * DAY, monday - (i - 1) * 7 * DAY)["expense"] for i in range(2, 6)]
    average = sum(prev) / 4 if all(prev) else None
    month = period(last_month, first)
    prior = period(earlier, last_month)
    income, expense = month["income"], month["expense"]
    net = income - expense if income is not None and expense is not None else None
    days = (first - last_month).days
    costs = expense / days if expense else None
    assets = snapshots(conn)
    values = {r["date"]: r["assets"] - r["debt"] for r in conn.execute("SELECT * FROM wealth_snapshots")}
    before, after = values.get(prior["end"]), values.get(month["end"])
    liquid = conn.execute("SELECT available FROM wealth_snapshots ORDER BY date DESC LIMIT 1").fetchone()
    runway = liquid[0] * days // expense if liquid and expense else None
    month.update(net=net / 100 if net is not None else None, savings_pct=percent(net, income),
                 income_change_pct=change(income, prior["income"]), expense_change_pct=change(expense, prior["expense"]),
                 daily_cost=round(costs / 100, 2) if costs else None,
                 net_worth_change=(after - before) / 100 if before is not None and after is not None else None)
    week.update(average=round(average / 100, 2) if average else None, change_pct=change(week["expense"], average))
    for p in (week, month):
        p["categories"] = [dict(name=CATEGORIES.get(k, "未分类"), amount=v / 100) for k, v in p["categories"].most_common()]
        for key in ("income", "expense"):
            p[key] = p[key] / 100 if p[key] is not None else None
    recurring = repeated(rows, today)
    advice = []
    if assets and assets[0]["date"] < month["end"]:
        alerts.append(f"最近一次资产盘点为 {assets[0]['date']}，可动用余额可能已经变化。")
    if month["net_worth_change"] is None:
        advice.append(f"按实际余额补齐 {prior['end']} 与 {month['end']} 两次月末盘点，才能判断净资产变化。")
    if not income or not expense:
        advice.append("上月缺少收入或支出记录，先核对工资到账、自动扣款及未同步账单。")
    elif net < 0:
        advice.append(f"上月已记支出比收入多 {-net / 100:,.2f} 元，先检查大额一次性支出和重复扣费。")
    if month["expense_change_pct"] is not None and month["income_change_pct"] is not None and month["expense_change_pct"] > month["income_change_pct"]:
        advice.append("上月已记支出增速高于收入增速，核对增长最大的开支是否还会继续。")
    if month["categories"]:
        key = month["categories"][0]
        advice.append(f"上月已记支出最大项为{key['name']}，共 {key['amount']:,.2f} 元。")
    if recurring:
        advice.append(f"疑似按月扣费合计每月 {sum(r['amount'] for r in recurring):,.2f} 元，核对是否仍在使用。")
    if expense:
        advice.append("日均成本按上月已记支出除以全部自然日，漏记会高估可支撑天数。请用官方账单核对。")
    return dict(today=today.isoformat(), revision=store.revision(conn), alerts=alerts, health=health, week=week,
                month=month, snapshots=assets, recurring=recurring, runway_days=runway, advice=advice)


def summaries(report):
    week, month = report["week"], report["month"]

    def money(amount):
        return f"{amount:,.2f} 元" if amount is not None else "缺记录"

    def delta(value):
        return f"{value:+.1f}%" if value is not None else "样本不足"

    w = f"已记支出 {money(week['expense'])}，较前四周均值 {delta(week['change_pct'])}。"
    if week["categories"]:
        w += "、".join(f"{c['name']} {money(c['amount'])}" for c in week["categories"][:3]) + "。"
    if report["recurring"]:
        w += f"有 {len(report['recurring'])} 项疑似按月扣费。"
    m = (f"净资产变化 {money(month['net_worth_change'])}，已记日均支出 {money(month['daily_cost'])}。"
         f"收入环比 {delta(month['income_change_pct'])}，支出环比 {delta(month['expense_change_pct'])}，"
         f"储蓄率 {delta(month['savings_pct'])}。")
    if report["runway_days"] is not None:
        m += f"按{report['snapshots'][0]['date']}盘点约可支撑 {report['runway_days']} 天，漏记会高估。"
    else:
        m += "盘点可用资金并核对支出后再估算可支撑天数。"
    return [{"id": "week-" + week["end"], "title": week["end"] + " · 上周回顾", "body": w},
            {"id": "month-" + month["end"], "title": month["end"][:7] + " · 月度经营", "body": m}]
