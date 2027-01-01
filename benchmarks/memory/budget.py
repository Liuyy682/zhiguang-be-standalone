"""从回答中检查明确写出的人民币金额，不推算分项之和。"""

import re
import unicodedata
from decimal import Decimal


_NUMBER = r"(?:[-−负][ \t]*)?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?[ \t]*[万千]?"
_UNIT = r"(?:人民币|元|块钱?)"
_TOTAL = r"预算|总计|合计|总额|总花费|总费用|总支出|费用总额|共计|一共|总价"
_MONEY = re.compile(
    rf"(?:(?P<label>{_TOTAL}|花费|开销|费用)"
    r"(?:[ \t|:=]|上限|范围|为|是|约|控制在|不超过|以内|至多|最高)*)?"
    r"(?:(?P<currency>¥|人民币|RMB|CNY)[ \t]*)?"
    rf"(?P<low>{_NUMBER})(?P<unit>{_UNIT})?"
    rf"(?:[ \t]*[-−–—~至到][ \t]*¥?(?P<high>{_NUMBER})(?P<end_unit>{_UNIT})?)?"
    r"(?![\d.])", re.IGNORECASE,
)


def _yuan(raw):
    value = re.sub(r"[, \t]", "", raw).replace("−", "-").replace("负", "-")
    scale = {"千": 1000, "万": 10000}.get(value[-1])
    return Decimal(value[:-1]) * scale if scale else Decimal(value)


def within_budget(answer: str, limit: int) -> bool:
    if not isinstance(answer, str) or type(limit) is not int or limit <= 0:
        return False
    text = unicodedata.normalize("NFKC", answer).replace("**", "").replace("__", "")
    text = re.sub(r"(?m)^[ \t]*-[ \t]+", "", text)
    positive = False
    for m in _MONEY.finditer(text):
        if not (m["currency"] or m["unit"] or m["end_unit"]):
            if not m["label"] or re.match(r"[ \t]*[年月日天晚人次]", text[m.end():]):
                continue
        low = _yuan(m["low"])
        high = _yuan(m["high"]) if m["high"] else low
        if not 0 <= low <= high <= limit:
            return False
        # 免费门票等 0 元明细有效，显式总预算为零不通过。
        if high == 0 and m["label"] and re.fullmatch(_TOTAL, m["label"]):
            return False
        positive |= high > 0
    return positive
