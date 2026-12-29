"""Calendar-aware spending comparisons and ledger-derived habit feedback."""
from __future__ import annotations

from calendar import monthrange
from collections import Counter, defaultdict
from datetime import date, datetime, timedelta, timezone
import csv
import io

from .model import CATEGORIES, NATURES, cents, iso_date, compute, effective_settings, from_totals


def money_cents(tx):
    return int(tx["amount_cents"]) if tx.get("amount_cents") is not None else cents(tx["amount"])


def period_bounds(period: str, anchor: date, today: date | None = None):
    today = today or date.today()
    if anchor > today:
        raise ValueError("不能分析未来周期")
    if period == "week":
        start = anchor - timedelta(days=anchor.weekday())
        end = min(today, start + timedelta(days=6))
        previous_start = start - timedelta(days=7)
        previous_end = previous_start + (end - start)
    elif period == "month":
        start = anchor.replace(day=1)
        end = min(today, anchor.replace(day=monthrange(anchor.year, anchor.month)[1]))
        previous_start = (start - timedelta(days=1)).replace(day=1)
        previous_last = monthrange(previous_start.year, previous_start.month)[1]
        full = end.day == monthrange(end.year, end.month)[1]
        previous_end = previous_start.replace(day=previous_last if full else min(end.day, previous_last))
    else:
        start = anchor.replace(month=1, day=1)
        end = min(today, anchor.replace(month=12, day=31))
        previous_start = start.replace(year=start.year - 1)
        previous_end = date(end.year - 1, end.month, min(end.day, monthrange(end.year - 1, end.month)[1]))
    return {"period": period, "start": start.isoformat(), "end": end.isoformat(),
            "previous_start": previous_start.isoformat(), "previous_end": previous_end.isoformat()}


def summarize(items, period="month", anchor=None, category_id="", detail_tag="", today=None):
    today = today or date.today()
    bounds = period_bounds(period, anchor or today, today)
    current = [t for t in items if t["type"] == "expense" and bounds["start"] <= t["occurred_on"] <= bounds["end"]]
    previous = [t for t in items if t["type"] == "expense" and bounds["previous_start"] <= t["occurred_on"] <= bounds["previous_end"]]
    total = sum(map(money_cents, current))
    prior = sum(map(money_cents, previous))

    def breakdown(field, labels):
        groups = Counter()
        for tx in current:
            groups[tx[field]] += money_cents(tx)
        return [{"id": key, "name": labels[key], "amount": value / 100,
                 "share": round(value * 100 / total, 2) if total else 0}
                for key, value in sorted(groups.items(), key=lambda kv: (-kv[1], kv[0]))]

    grouped = Counter()
    entries = defaultdict(list)
    for tx in current:
        if category_id and tx["category_id"] != category_id:
            continue
        if detail_tag and tx["detail_tag"] != detail_tag:
            continue
        key = tx["occurred_on"][:7] if period == "year" else tx["occurred_on"]
        grouped[key] += money_cents(tx)
        entries[key].append({"date":tx["occurred_on"], "amount":money_cents(tx)/100,
                             "name":CATEGORIES[tx["category_id"]], "note":tx.get("note","")})
    if period == "year":
        keys = [f"{bounds['start'][:4]}-{m:02}" for m in range(1, int(bounds["end"][5:7]) + 1)]
    else:
        start, end = iso_date(bounds["start"]), iso_date(bounds["end"])
        keys = [(start + timedelta(days=i)).isoformat() for i in range((end - start).days + 1)]
    return {**bounds, "total": total / 100, "previous_total": prior / 100, "delta": (total - prior) / 100,
            "delta_pct": round((total - prior) * 100 / prior, 2) if prior else (None if total else 0),
            "categories": breakdown("category_id", CATEGORIES), "natures": breakdown("nature", NATURES),
            "trend": [{"key": key, "amount": grouped[key] / 100, "entries":entries[key]} for key in keys],
            "tags": sorted({t["detail_tag"] for t in current if t["detail_tag"] and (not category_id or t["category_id"] == category_id)}),
            "record_count": len(current)}


def _total(rows):
    return sum(money_cents(t) for t in rows)


def _scenario(settings, stats, reduction, today):
    """Reprice the same observation window, without changing the actual ledger."""
    if reduction <= 0 or not stats["cost_ready"]:
        return None
    expense = int(stats["total_expense_cents"]) - reduction
    if expense < 0 or (expense == 0 and settings["expense_mode"] == "ledger"):
        return None
    birth = iso_date(settings["birth_date"]) if settings["birth_date"] else None
    def as_date(key):
        return iso_date(stats[key]) if stats[key] else None
    alternative = from_totals(settings, today, birth,
                              {"income": int(stats["total_income_cents"]), "expense": expense},
                              as_date("first_record"), as_date("last_record"), stats["excluded_count"])
    return {"amount": reduction / 100, "daily": alternative["avg_daily_expense"],
            "hours": (alternative["freedom_days_exact"] - stats["freedom_days_exact"]) * 24,
            "lights": alternative["lit_count"] - stats["lit_count"]}


def review(items, report, settings, today=None):
    today = today or date.today()
    config = effective_settings(settings)
    stats = compute(settings, items, today)
    expenses = [t for t in items if t["type"] == "expense"]

    def between(start, end):
        return [t for t in expenses if start <= t["occurred_on"] <= end]

    def top(rows):
        if not rows:
            return None
        t = max(rows, key=money_cents)
        return {"date": t["occurred_on"], "amount": money_cents(t)/100,
                "category": CATEGORIES[t["category_id"]], "note": t.get("note", "")[:60]}

    current = between(report["start"], report["end"])
    previous = between(report["previous_start"], report["previous_end"])
    def by_category(rows):
        groups = Counter()
        for t in rows:
            groups[t["category_id"]] += money_cents(t)
        return groups
    now, prior = by_category(current), by_category(previous)
    changes = sorted(((k, now[k]-prior[k]) for k in now.keys() | prior.keys() if now[k]!=prior[k]),
                     key=lambda p: (-abs(p[1]),p[0]))
    drivers = [{"name": CATEGORIES[k], "delta": v/100, "before": prior[k]/100, "after": now[k]/100}
               for k,v in changes[:3]]
    days = Counter()
    for t in current:
        days[t["occurred_on"]] += money_cents(t)
    peak = days.most_common(1)
    valid_amount = _total([t for t in current if not config["birth_date"] or t["occurred_on"] >= config["birth_date"]])
    monday = today - timedelta(days=today.weekday())
    start = monday - timedelta(days=7)
    last = between(start.isoformat(), (monday-timedelta(days=1)).isoformat())
    this = between(monday.isoformat(), today.isoformat())
    comparable = between(start.isoformat(), (today-timedelta(days=7)).isoformat())
    unknown = [t for t in last+this if t["category_id"]=="uncategorized"]
    # Only explicit discretion or repeated, comparable decisions warrant an experiment.
    choices = ([t for t in this if t["nature"]=="avoidable"]
               or [t for t in last if t["nature"]=="avoidable"]
               or [t for t in last if t["nature"]=="adjustable"])
    if not choices:
        counts = Counter(t["category_id"] for t in last if t["nature"]=="unset")
        choices = [t for t in last if t["nature"]=="unset" and t["category_id"] in
                   ("transport", "snack_drink", "entertainment") and counts[t["category_id"]] >= 2]
    action = None
    if choices:
        picked = max(choices, key=money_cents)
        category = picked["category_id"]
        same = [t for t in last if t["category_id"]==category]
        amount = money_cents(picked)
        # A comparison price, not a spending limit or an assertion of avoidability.
        discount = amount if picked["nature"]=="avoidable" else (amount + 2)//5
        if discount:
            action = {**top([picked]), "key":category, "nature":picked["nature"],
                      "tag":picked.get("detail_tag", ""),
                      "count":len(same), "last_amount":_total(same)/100,
                      "this_amount":_total([t for t in this if t["category_id"]==category])/100,
                      "target":(amount-discount)/100, "saving":discount/100,
                      "simulation":_scenario(config,stats,discount,today)}
    return {"annual":_total([t for t in current if t.get("detail_tag", "").startswith("年度")])/100,
            "drivers":drivers, "largest":top(current), "previous_largest":top(previous),
            "days_with_expense":len(days), "peak": {"date":peak[0][0], "amount":peak[0][1]/100} if peak else None,
            "unknown":now["uncategorized"]/100, "unset":_total([t for t in current if t["nature"]=="unset"])/100,
            "mode":stats["expense_mode"], "daily":stats["avg_daily_expense"],
            "simulation":_scenario(config,stats,valid_amount,today),
            "week": {"start":(monday+timedelta(days=7)).isoformat(), "end":(monday+timedelta(days=13)).isoformat(),
                     "last_start":start.isoformat(), "today":today.isoformat(),
                     "last":_total(last)/100, "this":_total(this)/100, "previous_same":_total(comparable)/100,
                     "last_days":len({t["occurred_on"] for t in last}), "unknown":top(unknown), "action":action}}


def csv_report(items, report):
    output = io.StringIO(newline="")
    writer = csv.writer(output)

    def write(values):
        # CSV remains a text report, never a spreadsheet formula carrier.
        writer.writerow(["'" + x if isinstance(x, str) and x.lstrip().startswith(("=", "+", "-", "@")) else x for x in values])

    write(["财富自由指南灯 · 消费报告"])
    write(["统计周期", report["start"], report["end"]])
    write(["本期生活消耗", report["total"], "上期同期", report["previous_total"]])
    write(["上期同期范围", report["previous_start"], report["previous_end"]])
    write(["变动", report["delta"], "变动百分比", report["delta_pct"] if report["delta_pct"] is not None else "上期为 0"])
    for name, field in [("主分类", "categories"), ("消费性质", "natures")]:
        write([])
        write([name, "金额", "占比 %"])
        for row in report[field]:
            write([row["name"], f"{row['amount']:.2f}", row["share"]])
    write([])
    write(["日期", "主分类", "快捷标签", "消费性质", "金额", "备注"])
    for tx in sorted(items, key=lambda x: (x["occurred_on"], x["id"]), reverse=True):
        if tx["type"] == "expense" and report["start"] <= tx["occurred_on"] <= report["end"]:
            write([tx["occurred_on"], CATEGORIES[tx["category_id"]], tx["detail_tag"], NATURES[tx["nature"]],
                   f"{money_cents(tx) / 100:.2f}", tx["note"]])
    return "\ufeff" + output.getvalue()


def registration(tx):
    """Local write date, never the date of the purchase or the restore."""
    key = tx.get("entry_key") or ""
    if tx.get("system_kind") or key.startswith("phone:"):
        return None
    try:
        raw = tx.get("created_at")
        stamp = datetime.fromisoformat(raw)
        if stamp.tzinfo:
            stamp = stamp.astimezone(timezone(timedelta(hours=8)))
        return stamp.date(), "import" if key.startswith("bill:") else "entry"
    except (ValueError, TypeError, OverflowError):
        return None


def habit_summary(items, presets=(), last_review="", today=None, archive=None):
    today = today or date.today()
    rows = [t for t in items if not t.get("system_kind") and iso_date(t["occurred_on"]) <= today]
    # A later reconciliation can attach a bill key to an earlier entry.
    # Verified archive labels therefore take precedence over inferred sources.
    activity = {}
    backfill = False
    for t in rows:
        event = registration(t)
        if not event or event[0] > today:
            continue
        day, kind = event
        if kind == "import" or day not in activity:
            activity[day] = kind
        backfill |= (day - iso_date(t["occurred_on"])).days >= 7
    for key, kind in (archive or {}).items():
        day = iso_date(key)
        if day <= today:
            activity[day] = kind
    days = sorted(activity)
    longest, run = 0, 0
    previous = None
    for day in days:
        run = run + 1 if previous and day - previous == timedelta(days=1) else 1
        longest = max(longest, run)
        previous = day
    current = run if days and (today - days[-1]).days <= 1 else 0
    denominator = min(30, (today - days[0]).days + 1) if days else 30
    recent = sum((today - d).days < denominator for d in days)
    monday = today - timedelta(days=today.weekday())
    grid_start = monday - timedelta(weeks=11)
    grid = []
    for i in range(84):
        day = grid_start + timedelta(days=i)
        count = int(day in activity)
        grid.append({"date": day.isoformat(), "count": count, "level": 3*count,
                     "source": activity.get(day), "future": day > today})
    # A batch must not create a fictitious daily routine or a reminder spike.
    yesterday = today - timedelta(days=1)
    regular = sum(1 for d in days if 0 < (today-d).days <= 14 and activity[d] == "entry")
    yesterday_has_flow = any(t["occurred_on"] == yesterday.isoformat() for t in rows)
    previous_week = [t for t in rows if monday - timedelta(days=7) <= iso_date(t["occurred_on"]) < monday]
    uses = Counter((t["category_id"], t["detail_tag"]) for t in rows if t["type"] == "expense" and (today - iso_date(t["occurred_on"])).days < 90)
    frequent = sorted([dict(p, uses=uses[(p["category_id"], p["label"])]) for p in presets if uses[(p["category_id"], p["label"])]],
                      key=lambda p: (-p["uses"], p["id"]))[:4]
    categories = Counter(t["category_id"] for t in rows if t["type"] == "expense")
    achievements = [
        ("first", "第一笔真实记录", len(days), 1), ("days7", "七日有迹可循", len(days), 7),
        ("streak7", "连续一周", longest, 7), ("days30", "一个月的证据", len(days), 30),
        ("streak30", "连续三十天", longest, 30), ("days100", "百日账本", len(days), 100),
        ("tiny", "一块钱也有姓名", int(any(money_cents(t) <= 100 for t in rows)), 1),
        ("drink10", "饮料零食监察员", categories["snack_drink"], 10),
        ("meal50", "民以食为天", categories["meal"], 50),
        ("monday4", "星期一也没逃掉", sum(d.weekday() == 0 for d in days), 4),
        ("archaeology", "账本考古队", int(backfill), 1),
    ]
    return {"recorded_days": len(days), "current_streak": current, "longest_streak": longest,
            "coverage_days": recent, "coverage_denominator": denominator, "coverage_pct": round(recent * 100 / denominator),
            "grid": grid, "frequent_presets": frequent,
            "registration_days": [{"date": d.isoformat(), "source": activity[d], "age": (today-d).days} for d in days],
            "flow_days": len({t["occurred_on"] for t in rows}),
            "missed_prompt": "昨天没有登记或流水。若有遗漏，可补记真实收支。"
                if regular >= 7 and yesterday not in activity and not yesterday_has_flow else None,
            "weekly_review": {"key": monday.isoformat(), "anchor": (monday - timedelta(days=1)).isoformat(),
                              "available": bool(previous_week), "unread": bool(previous_week) and last_review != monday.isoformat()},
            "achievements": [{"id": key, "name": name, "current": count, "target": goal, "unlocked": count >= goal}
                             for key, name, count, goal in achievements]}
