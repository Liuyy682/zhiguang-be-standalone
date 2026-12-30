import json
import unittest
from collections import Counter
from common import cases
from scorers import check,contexts,matches,score,usage


class Scores(unittest.TestCase):
    def test_memory_variants_and_near_misses(self):
        for rule, good, bad in [
            ("300以内", "预算上限为 ３００ 元", "预算上限为1300元"),
            ("450以内", "预算控制在450元以内", "行程450天以内"),
            ("预算不超过400元", "400 元以内", "住宿费400元"),
            ("300元", "费用，300.00 元", "预算1,300元"),
            ("500元", "500 元预算", "总计1.500元"),
            ("不用感叹号", "写作时不要使用感叹号", "写作时使用感叹号"),
            ("不用表情", "始终不使用表情符号", "可以使用表情"),
            ("用短标题不超过六字", "使用不超过 6 字的短标题", "标题不超过十六字"),
            ("用短标题不超过六字", "标题要短，不超过六字", "标题要短。摘要不超过六字"),
            ("包含交通和住宿", "列出住宿、交通安排", "列出交通，不安排住宿"),
            ("骑车", "骑行游览", "全程不骑车"),
        ]:
            with self.subTest(rule=rule):
                self.assertTrue(matches(rule, [{"content": good}]))
                self.assertFalse(matches(rule, [{"content": bad}]))

    def test_negation_is_local(self):
        for rule, negative, positive in [
            ("打车", "不安排打车方案", "返程建议打车"),
            ("源码", "没有单独的“源码”小节", "附上源代码"),
            ("骑车", "全程不骑车", "可选骑行"),
        ]:
            with self.subTest(rule=rule):
                self.assertTrue(check(negative, {"must_not_contain": rule}))
                self.assertFalse(check(negative, {"must_contain_all": [rule]}))
                self.assertFalse(check(negative + "，" + positive, {"must_not_contain": rule}))
                self.assertTrue(check(positive + "，" + negative, {"must_contain_all": [rule]}))

    def test_markdown_title(self):
        for title in ["# 容器", "**标题：** 云原生", "标题：**消息队列**"]:
            self.assertTrue(check(title + "\n正文第一段", {"title_max_chars": 4}))
        for title in ["**容器隔离**", "索引入门"]:
            self.assertTrue(check(title + "\n\n正文第一段", {"title_max_chars": 4}))
        self.assertFalse(check("# 消息队列概览\n## 概览", {"title_max_chars": 4}))
        self.assertFalse(check("正文第一段。\n\n## 概览", {"title_max_chars": 4}))

    def test_checks(self):
        for k,v,good,bad in [
            ("must_contain_all",["交通","住宿"],"交通便利，住宿舒适","交通便利，交通快捷"),
            ("no_emoji",True,"公园风景很好","公园风景很好😊"),
            ("no_exclamation",True,"公园风景很好","公园风景很好!"),
            ("title_max_chars",4,"标题：城市漫步\n出发","标题：城市漫步吧"),
            ("max_budget",300,"游玩3天预算300元","预算200元，另选301元"),
            ("must_not_contain","打车","建议全程步行","标题：打车\n建议步行")]:
            with self.subTest(k=k):
                self.assertTrue(check(good,{k:v}))
                for text in ("","好","......",bad):
                    self.assertFalse(check(text,{k:v}))
        for bad in ("2026年5月3日出游","游玩时间3天","预算为0元","预算为301"):
            self.assertFalse(check(bad,{"max_budget":300}))
        self.assertFalse(check("公园风景很好",{"title_max_chars":10}))

    def test_schema(self):
        data=cases()
        self.assertEqual(len(data),30)
        self.assertEqual(list(Counter(r["category"] for r in data).values()),[5]*6)
        names="cross_session_reuse preference_update preference_reversal scene_isolation_override negative_anti_pollution ambiguous_followup".split()
        self.assertEqual(Counter(r["category"] for r in data),dict.fromkeys(names,5))
        updates=[r for r in data if r["category"]=="preference_update"]
        self.assertGreaterEqual(sum(t["input"].startswith("以后控制") for r in updates for t in r["turns"]),2)
        self.assertTrue(any(len(set(t["input"] for t in r["turns"]))<len(r["turns"]) for r in updates))
        negatives=[r for r in data if r["category"]=="negative_anti_pollution"]
        self.assertEqual(sum(not r["expected_active_before_query"] for r in negatives),3)
        for r in data:
            if r["category"] in ("preference_update","preference_reversal"):
                self.assertTrue(r["forbidden_active_before_query"])
                self.assertEqual(r["forbidden_active_before_query"],r["forbidden_recalled_rules"])
            if r["category"]=="preference_reversal":
                a,b,c=[t["expected_candidates"] for t in r["turns"]]
                self.assertEqual(a,c)
                self.assertNotEqual(a,b)
                self.assertEqual(b,r["forbidden_recalled_rules"])
                self.assertEqual(a,r["expected_active_before_query"])
            if r["category"]=="scene_isolation_override":
                self.assertIn(r["hard_checks"]["must_not_contain"],r["forbidden_recalled_rules"])
                self.assertFalse(r["forbidden_active_before_query"])
            self.assertEqual(r["new_conversation"],r["category"]=="cross_session_reuse")
            self.assertTrue(r["hard_checks"])
            self.assertTrue(r["turns"])
            for t in r["turns"]+[r["query"]]:
                self.assertTrue(t["input"])
                for k in ("expected_candidates","forbidden_candidates","expected_persistence"):
                    self.assertIsInstance(t[k],list)
            for k in ("expected_active_before_query","forbidden_active_before_query","expected_recalled_rules","forbidden_recalled_rules"):
                for rule in r[k]:
                    self.assertNotIn(rule,r["query"]["input"])
            self.assertNotRegex(r["query"]["input"],"表情|感叹号|短标题|步行|打车|骑车|地铁|[0-9]")

    def test_wrong_recall(self):
        case=cases()[0]
        case["forbidden_recalled_rules"]=["过期"]
        def decision(content):
            return dict(kind="agent_decision",messages=[dict(role="system",content="memory_context"),
                dict(role="user",content=json.dumps(dict(type="memory_context",memories=[dict(content=content)])))])
        turn=dict(spec=case["query"],before=[],after=[],reply=dict(answer="周末出游推荐"),events=[decision("过期"),decision("不用表情")])
        row=dict(group="B",case=case,turns=[turn],before_query=[],after_query=[])
        m=score(row)["metrics"]
        self.assertEqual(m["recall_first"],[0,1])
        self.assertEqual(m["recall_first_forbidden"],[1,1])
        self.assertEqual(m["recall_final"],[1,1])
        self.assertEqual(m["recall_all"],[1,2])
        turn["events"]=[dict(kind="agent_decision",messages=[dict(role="system",content="memory_context")])]
        self.assertEqual(score(row)["context_bytes"],[0])
        item=dict(memory_id="old",content="不用表情")
        turn.update(before=[item],after=[item])
        self.assertEqual(score(row)["metrics"]["persistence_forbidden"],[0,1])
        turn["before"]=[]
        self.assertEqual(score(row)["metrics"]["persistence_forbidden"],[1,1])
        with self.assertRaises(ValueError):
            contexts(dict(messages=[dict(role="user",content="{")]))

class ExtractionScore(unittest.TestCase):
    def test_reconfirmation(self):
        from scorers import extracted
        skip = dict(action="SKIP",content="预算200元")
        self.assertEqual(extracted(dict(operations=[skip,{},dict(content=None),dict(content=" ")])),[skip])
        self.assertEqual(extracted(dict(candidates=[skip])),[skip])
