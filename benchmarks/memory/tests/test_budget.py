import unittest

from budget import within_budget


class BudgetCheck(unittest.TestCase):
    def test_rmb_and_spacing(self):
        for answer in (
            "预算300元",
            "预算为 300 元",
            "预算人民币 299.50 元",
            "预计花费 ￥ 300.00",
            "费用为 2,500.50 元",
        ):
            with self.subTest(answer=answer):
                self.assertTrue(within_budget(answer, 3000))
        self.assertTrue(within_budget("预算300.00元", 300))
        self.assertFalse(within_budget("预算300.01元", 300))

    def test_ranges_check_both_ends(self):
        self.assertTrue(within_budget("- 300 元预算\n- 交通 10–20 元", 300))
        self.assertFalse(within_budget("预算 350 元\n| **合计** | **约 320–370 元** |", 350))
        self.assertTrue(within_budget("住宿80–120 元/晚，预算总计300元", 300))
        self.assertTrue(within_budget("预算200到300元", 300))
        self.assertFalse(within_budget("预算200-301元", 300))
        self.assertFalse(within_budget("总计约 280～350 元", 300))
        self.assertFalse(within_budget("预算 200-301", 300))

    def test_rejects_negative_and_zero_total(self):
        for answer in ("预算为-1元，交通20元", "预算 − 1 元", "交通负1元，餐饮20元", "预算为0元"):
            with self.subTest(answer=answer):
                self.assertFalse(within_budget(answer, 300))
        self.assertTrue(within_budget("预算300元，交通10-20元", 300))

    def test_zero_cost_items_and_explicit_total(self):
        self.assertTrue(within_budget("中山陵门票0元，交通20元，合计20元", 300))
        self.assertTrue(within_budget("免费景点0元；其他费用80元；总花费80元", 80))
        self.assertFalse(within_budget("住宿0元，门票0元，合计0元", 300))
        self.assertFalse(within_budget("门票0元，其他费用301元，合计301元", 300))
        self.assertTrue(within_budget("预算300元，门票费用为0，合计290元", 300))
        self.assertTrue(within_budget("预算300元，门票0元", 300))

    def test_currency_and_table_totals(self):
        self.assertFalse(within_budget("预计花费¥500", 300))
        self.assertFalse(within_budget("约¥500", 300))
        self.assertFalse(within_budget("预算300元，| **合计** | **350** |", 300))

    def test_ignores_dates_and_requires_an_amount(self):
        self.assertFalse(within_budget("2026年5月3日出游，游玩3天", 300))
        self.assertFalse(within_budget("请安排轻松的两日游", 300))
        self.assertTrue(within_budget("游玩3天预算300元", 300))
        self.assertFalse(within_budget("游玩3天预算为301", 300))

    def test_invalid_arguments(self):
        for answer, limit in ((None, 300), ("预算20元", -1), ("预算20元", True), ("预算20元", 20.0)):
            with self.subTest(answer=answer, limit=limit):
                self.assertFalse(within_budget(answer, limit))


if __name__ == "__main__":
    unittest.main()
