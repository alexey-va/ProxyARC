"""Offline contract of the manual evaluator. No model or proxy credentials required."""

import json
import unittest
from pathlib import Path
from unittest.mock import patch

from router import RouterInput, RouterResult, classify, parse_router_json, router_input_from_dict

CASES_PATH = Path(__file__).with_name("cases.json")


class TestParseRouterJson(unittest.TestCase):
    def test_plain_json(self) -> None:
        result = parse_router_json('{"intent":"chat","confidence":0.9,"reason":"скорен"}')
        self.assertEqual((result.intent, result.confidence, result.reason), ("chat", 0.9, "скорен"))

    def test_bug_legacy_wire_name(self) -> None:
        for intent in ("bug_new", "bug_followup"):
            result = parse_router_json(json.dumps({"intent": intent}))
            self.assertEqual(result.intent, "bug")

    def test_fenced_json(self) -> None:
        raw = '```json\n{"intent":"skip","confidence":0.8,"reason":"флуд"}\n```'
        self.assertEqual(parse_router_json(raw).intent, "skip")

    def test_missing_and_invalid_intents_cannot_pass_as_skip(self) -> None:
        for raw in ('{}', '{"intent":"cht"}', '[]'):
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                parse_router_json(raw)
        self.assertTrue(parse_router_json('{"intent":"skip"}').ok)
        self.assertFalse(parse_router_json('{"intent":"skip",').ok)

    def test_partial_json_uses_the_second_attempt_but_explicit_skip_stops_at_one(self) -> None:
        partial = parse_router_json('{"intent":"chat",')
        skip = parse_router_json('{"intent":"skip"}')
        for responses in ([partial, skip], [skip]):
            with self.subTest(responses=responses), patch("router._openrouter_complete", side_effect=responses) as gateway:
                result = classify(RouterInput("player", "всем ку"), api_key="fixture", system_prompt="test")
                self.assertEqual(result, skip)
                self.assertEqual(gateway.call_count, len(responses))

    def test_an_empty_response_or_local_fallback_does_not_count_as_a_model_answer(self) -> None:
        self.assertFalse(RouterResult("skip", 0, "empty response", "").ok)
        self.assertFalse(RouterResult("skip", 0, "parse_failed", "{").ok)
        self.assertFalse(RouterResult("chat", 0.5, "fallback", '{"intent":"chat"}', model="heuristic").ok)


class TestRouterInputPayload(unittest.TestCase):
    def test_chat_permission_in_the_absence_of_an_explicit_flag(self) -> None:
        self.assertFalse(RouterInput("player", "всем ку").resolved_chat_allowed())
        for values in (
            {"raw_text": "!привет"}, {"source": "discord"}, {"directed_at_bot": True},
            {"reply_to_bot": True}, {"continuation_with_bot": True},
        ):
            with self.subTest(values=values):
                self.assertTrue(RouterInput("player", "привет", **values).resolved_chat_allowed())

    def test_the_same_followup_with_and_without_an_active_survey(self) -> None:
        cases = {case["id"]: case["input"] for case in json.loads(CASES_PATH.read_text(encoding="utf-8"))}
        public = router_input_from_dict(cases["bug_continue_after_route_bug"]).to_user_content()
        survey = router_input_from_dict(cases["survey_continue_after_route_bug"]).to_user_content()
        for payload in (public, survey):
            self.assertIn("message=на survival", payload)
            self.assertIn("chat_allowed=true", payload)
            self.assertIn("recent_routes:\n- 21:50:19 bug conf=0.92 «да вот ртп чето»", payload)
            self.assertNotIn("active_scenario_hint", payload)
        self.assertNotIn("active_bug_survey", public)
        self.assertIn("active_bug_survey=true\nsurvey_primary=grocer\nsurvey_ticket=RB-00007", survey)
