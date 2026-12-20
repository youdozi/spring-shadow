from dataclasses import dataclass, field
from datetime import datetime
from html.parser import HTMLParser
import re


FLOW = {
    "COMPARED": "비교 완료", "DELIVERED": "리포트 전달", "BLOCKED": "차단", "SKIPPED": "표본 생략",
    "FAILED": "비교 실패", "COLLECTOR_FAILURES": "전달 실패", "BASELINE_FAILURES": "선택 후 AS-IS 실패",
    "PENDING": "미완료", "OBSERVED": "수집기 관측", "DRAIN_TIMEOUTS": "수집 종료 시간 초과",
    "UNCONFIGURED": "미설정 구간 관측", "EXTERNAL_REPLAY_COMPARISONS": "외부 HTTP 응답 재생 비교",
}
STATUS = ("COMPARED", "SATURATED", "TIMED_OUT", "CANDIDATE_FAILED", "COMPARATOR_FAILED", "COLLECTION_FAILED",
          "CLOSED", "REMOTE_PROTOCOL_FAILED", "REMOTE_TRANSPORT_FAILED", "REMOTE_CONTRACT_MISMATCH",
          "REQUIRED_STEPS_MISSING", "STEP_BINDING_MISMATCH", "REMOTE_CIRCUIT_OPEN", "REMOTE_CIRCUIT_FAILED",
          "CANDIDATE_SIDE_EFFECT_BLOCKED", "REPLAY_MISSING", "REPLAY_EXTRA_CALL", "REPLAY_DUPLICATE",
          "REPLAY_REQUEST_CHANGED", "REPLAY_ORDER_CHANGED", "REPLAY_UNCONSUMED", "REPLAY_INVALID_KEY",
          "REPLAY_LIMIT_EXCEEDED", "REPLAY_UNSUPPORTED_RESPONSE", "REPLAY_SOURCE_CALL_FAILED",
          "REPLAY_EXPIRED", "REPLAY_CONTRACT_MISMATCH", "LOCAL_CIRCUIT_OPEN", "LOCAL_CIRCUIT_FAILED",
          "REMOTE_AUTHENTICATION_FAILED")
SAMPLING = ("SELECTED", "FIXED_SKIP", "ADAPTIVE_SKIP", "REPORT_CAPACITY_SKIP")
STATISTICS = {"mean": "평균", "p50": "p50", "p95": "p95", "p99": "p99", "max": "최대"}
AXIS_COUNTS = {
    "value": {"comparable": "값 비교 표본", "other": "값 불일치", "excluded": "값 제외·오류",
              "disabled": "값 비활성", "error": "값 비교 오류"},
    "time": {"comparable": "시간 비교 표본", "numerator": "시간 퇴행", "excluded": "시간 제외·오류",
             "disabled": "시간 비활성", "error": "시간 비교 오류"},
}
DECISIONS = {"PASS": "PASS", "HOLD": "HOLD", "INSUFFICIENT": "표본부족"}


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def exactly_one(items, label):
    items = list(items)
    require(len(items) == 1, f"Expected one {label}, found {len(items)}")
    return items[0]


@dataclass
class Element:
    tag: str
    attrs: dict
    children: list = field(default_factory=list)

    def find(self, tag):
        for child in self.children:
            if isinstance(child, Element) and not child.hidden:
                if child.tag == tag:
                    yield child
                yield from child.find(tag)

    @property
    def hidden(self):
        return "hidden" in self.attrs or self.attrs.get("aria-hidden") == "true"

    def text(self):
        return "".join(child if isinstance(child, str) else child.text()
                       for child in self.children if isinstance(child, str) or not child.hidden).strip()


class ReportMarkup(HTMLParser):
    VOID = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr"}

    def __init__(self, source):
        super().__init__()
        self.root = Element("", {})
        self.stack = [self.root]
        self.feed(source)
        self.close()
        require(len(self.stack) == 1, "Unclosed HTML element")

    def handle_starttag(self, tag, attrs):
        element = Element(tag, dict(attrs))
        self.stack[-1].children.append(element)
        if tag not in self.VOID:
            self.stack.append(element)

    def handle_endtag(self, tag):
        require(self.stack[-1].tag == tag, f"Unexpected HTML closing tag {tag}")
        self.stack.pop()

    def handle_data(self, data):
        self.stack[-1].children.append(data)


def count_values(container):
    values = {}
    for listing in container.find("dl"):
        for item in listing.find("div"):
            name = exactly_one(item.find("dt"), "count label").text()
            display = exactly_one(item.find("dd"), f"count for {name}").text()
            require(name not in values, f"Duplicate HTML count {name}")
            require(re.fullmatch(r"[0-9]+", display) is not None, f"Invalid HTML count {name}: {display}")
            values[name] = display
    return values


def metric_key(name, **labels):
    return name, tuple(sorted(labels.items()))


def parse_report(source, scope_labels):
    root = ReportMarkup(source).root
    display = {}
    sections = list(root.find("section"))

    def section(id):
        return exactly_one((item for item in sections if item.attrs.get("id") == id), f"section {id}")

    def put(name, text, **labels):
        key = metric_key(name, **labels)
        require(key not in display, f"Duplicate HTML metric {key}")
        display[key] = text

    header = exactly_one(root.find("header"), "report header")
    prefix = "수집 기간 (UTC) "
    period = exactly_one((p.text() for p in header.find("p") if p.text().startswith(prefix)), "UTC period")
    timestamps = period.removeprefix(prefix).split(" ~ ")
    require(len(timestamps) == 2 and all(stamp.endswith("Z") for stamp in timestamps), "Invalid UTC period")
    for boundary, stamp in zip(("start", "end"), timestamps):
        put("period_seconds", stamp, boundary=boundary)
    title = exactly_one(section("decision").find("h2"), "decision heading").text()
    state = exactly_one((state for state, text in DECISIONS.items() if text == title), f"decision {title}")
    put("decision", title, state=state)

    counts = count_values(section("flow"))
    flow_fields = set(FLOW.values()) | set(STATUS) | set(SAMPLING)
    require(set(counts) == flow_fields, f"HTML flow fields missing={flow_fields - counts.keys()}, unexpected={counts.keys() - flow_fields}")
    for kind, label in FLOW.items():
        put("flow", counts[label], kind=kind)
    for status in STATUS:
        put("outcomes", counts[status], status=status)
    for decision in SAMPLING:
        put("sampling", counts[decision], decision=decision)

    found = set()
    for item in sections:
        if "scope" not in item.attrs.get("class", "").split():
            continue
        title = exactly_one(item.find("h2"), "scope heading").text()
        require(title in scope_labels and title not in found, f"Unexpected or duplicate HTML scope {title}")
        found.add(title)
        scope = scope_labels[title]
        counts = count_values(item)
        for axis, names in AXIS_COUNTS.items():
            for kind, name in names.items():
                require(name in counts, f"Missing HTML count {scope}/{name}")
                put("axis_count", counts.pop(name), scope=scope, axis=axis, kind=kind)
        for kind, count in counts.items():
            put("structure", count, scope=scope, kind=kind)
        ratios = exactly_one((p.text() for p in item.find("p") if p.text().startswith("값 일치율 ")),
                             f"{scope} ratio row")
        parsed = re.fullmatch(r"값 일치율 (비활성|—|\d+\.\d{3}%) · 시간 퇴행률 (비활성|—|\d+\.\d{3}%)", ratios)
        require(parsed is not None, f"Invalid HTML ratios {scope}: {ratios}")
        for axis, ratio in zip(("value", "time"), parsed.groups()):
            if ratio.endswith("%"):
                put("axis_percent", ratio, scope=scope, axis=axis)
            else:
                put("axis_enabled", ratio, scope=scope, axis=axis)

        tables = list(item.find("table"))
        if not tables:
            exactly_one((p for p in item.find("p") if p.text() == "실행 시간 통계 없음"), f"{scope} unavailable timing")
            continue
        table = exactly_one(tables, f"{scope} timing table")
        header = exactly_one(table.find("thead"), f"{scope} timing header")
        require([cell.text() for cell in header.find("th")] == ["통계", "AS-IS (ms)", "TO-BE (ms)", "개선율"],
                f"Invalid HTML timing units or columns {scope}")
        body = exactly_one(table.find("tbody"), f"{scope} timing body")
        rows = list(body.find("tr"))
        require(len(rows) == len(STATISTICS), f"Wrong HTML timing row count {scope}")
        for row in rows:
            label = exactly_one(row.find("th"), f"{scope} timing row heading").text()
            statistic = exactly_one((key for key, text in STATISTICS.items() if text == label), f"statistic {label}")
            cells = [cell.text() for cell in row.find("td")]
            require(len(cells) == 3 and all(re.fullmatch(r"\d+\.\d{6}", cell) for cell in cells[:2])
                    and re.fullmatch(r"—|-?\d+\.\d{3}%", cells[2]), f"Invalid HTML timing cells {scope}/{label}")
            for side, cell in zip(("as-is", "to-be"), cells):
                put("execution_milliseconds", cell, scope=scope, side=side, statistic=statistic)
            if cells[2] != "—":
                put("improvement_percent", cells[2], scope=scope, statistic=statistic)
        notes = [p for p in item.find("p") if p.text() == "p50·p95·p99와 해당 개선율은 근사치입니다."]
        ranges = [detail for detail in item.find("details") if any(
            summary.text() == "참값 범위 (ns) 및 개선율 범위" for summary in detail.find("summary"))]
        if notes or ranges:
            exactly_one(notes, f"{scope} approximation note")
            put("quantiles_approximate", "1", scope=scope)
            details = exactly_one(ranges, f"{scope} quantile ranges")
            for entry in details.find("li"):
                match = re.fullmatch(r"(p50|p95|p99) · AS-IS (\d+)–(\d+) · TO-BE (\d+)–(\d+) · 개선율 "
                                     r"(-?\d+\.\d{3}%) ~ (-?\d+\.\d{3}%)", entry.text())
                require(match is not None, f"Invalid HTML quantile range {scope}: {entry.text()}")
                statistic, left_low, left_high, right_low, right_high, low, high = match.groups()
                for bound, left, right, improvement in (("lower", left_low, right_low, low),
                                                        ("upper", left_high, right_high, high)):
                    for side, nanos in (("as-is", left), ("to-be", right)):
                        put("quantile_bound_milliseconds", f"{int(nanos) / 1_000_000:.6f}",
                            scope=scope, statistic=statistic, side=side, bound=bound)
                    put("improvement_bound_percent", improvement, scope=scope, statistic=statistic, bound=bound)
    require(found == set(scope_labels), f"Missing HTML scopes {scope_labels.keys() - found}")
    return display


def displayed_number(name, text):
    if name == "period_seconds":
        return datetime.fromisoformat(text.replace("Z", "+00:00")).timestamp()
    if name == "decision":
        return 1
    if name == "axis_enabled":
        return int(text != "비활성")
    return float(text.removesuffix("%"))


def verify_rendered(display, key, expected):
    require(key in display, f"Missing HTML metric {key}")
    name, _ = key
    rendered = display[key]
    actual = displayed_number(name, rendered)
    tolerance = {"execution_milliseconds": 0.00000051, "axis_percent": 0.00051,
                 "improvement_percent": 0.00051, "improvement_bound_percent": 0.00051}
    require(abs(actual - expected) <= tolerance.get(name, 0), f"HTML {key}: {rendered} differs from expected {expected}")
    return rendered
