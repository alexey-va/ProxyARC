#!/usr/bin/env python3
"""Offline checks for bug-agent UX: action hints + optional live simulate on Velocity."""

from __future__ import annotations

import json
import os
import subprocess
import sys
import time
from pathlib import Path


def test_hint_scenarios() -> None:
    """Run the same action hints that are shipped in ProxyARC and checked in CI."""
    subprocess.run(
        [
            "./gradlew", "test",
            "--tests", "ru.arc.ai.BugSurveyActionHintTest",
            "--tests", "ru.arc.ai.routing.BugIntentHandlerTest",
            "--tests", "ru.arc.ai.routing.survey.*",
            "--tests", "ru.arc.ai.tickets.BugTicketDialogContextTest",
        ],
        cwd=Path(__file__).resolve().parents[2],
        check=True,
    )


LIVE_STEPS = [
    ("vague", "есть бага", False),
    ("rtp_detail", "rtp не работает в мире биомов", True),
    ("menu_ui", "в меню написано скорен лох", True),
    ("resolved", "123", True),
]


def live_simulate(host: str, token: str, player: str = "SimTestPlayer") -> None:
    import urllib.error
    import urllib.request

    print(f"\n=== Live simulate on {host} player={player} ===")
    results = []
    for step_id, message, reply in LIVE_STEPS:
        body = json.dumps(
            {"player": player, "message": message, "reply_to_bot": reply},
            ensure_ascii=False,
        ).encode()
        req = urllib.request.Request(
            f"http://127.0.0.1:25825/ops/assistant/simulate",
            data=body,
            headers={
                "Authorization": f"Bearer {token}",
                "Content-Type": "application/json",
            },
            method="POST",
        )
        t0 = time.time()
        try:
            proc = subprocess.run(
                ["ssh", host, f"curl -sS -m 90 -H 'Authorization: Bearer {token}' -H 'Content-Type: application/json' -d @-", "http://127.0.0.1:25825/ops/assistant/simulate"],
                input=body,
                capture_output=True,
                timeout=100,
            )
            raw = proc.stdout.decode()
            dt = time.time() - t0
            payload = json.loads(raw)
            ok = payload.get("ok") and payload.get("agentWait", "").startswith("completed")
            status = "OK" if ok else "FAIL"
            print(f"{status} {step_id} ({dt:.1f}s) intent={payload.get('intent')} wait={payload.get('agentWait')}")
            results.append((step_id, ok, dt, payload))
        except Exception as e:
            print(f"FAIL {step_id}: {e}")
            results.append((step_id, False, 0, {}))
    failed = sum(1 for _, ok, _, _ in results if not ok)
    print(f"\nLive: {len(results) - failed}/{len(results)} passed")
    if failed:
        sys.exit(1)


def main() -> None:
    test_hint_scenarios()
    if os.environ.get("RUN_LIVE_AGENT_SIM") == "1":
        host = os.environ.get("MC_VELOCITY_HOST", "velocity")
        token = os.environ.get("PROXYARC_OPS_TOKEN", "")
        if not token:
            print("SKIP live: set PROXYARC_OPS_TOKEN")
            return
        live_simulate(host, token)


if __name__ == "__main__":
    main()
