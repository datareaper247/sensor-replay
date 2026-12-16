"""Simulate delayed delivery and a controller reboot on the local demo server."""

import json
import sys
import time
from urllib.request import Request, urlopen
from uuid import uuid4

base = f"http://127.0.0.1:8080/devices/bed-{uuid4().hex[:8]}"
now = time.time_ns() // 1_000_000


def send(seq, seconds_ago, boot="a"):
    data = {"boot": boot, "seq": seq, "measuredMs": now - seconds_ago * 1000, "milliC": 21000 + seq}
    request = Request(base + "/readings", json.dumps(data).encode(), {"Content-Type": "application/json"})
    with urlopen(request, timeout=5) as response:
        if response.status != 204:
            sys.exit(f"Unexpected response: {response.status}")


def status(label, query=""):
    with urlopen(base + "/status" + query, timeout=5) as response:
        state = json.load(response)
    latest = state["latest"]
    print(f"{label:16} {latest['boot']}/{latest['seq']}  "
          f"count={state['count']}  stale={state['stale']}  gaps={state['gaps']}")
    return state


print(base)
send(1, 900)
status("Buffered sample")
send(3, 60)
before = status("Missing sample")
send(2, 120)
send(2, 120)
after = status("Backfilled")
send(1, 5, "b")
reboot = status("Restarted")
past = status("Earlier view", f"?through={before['through']}")
if not (before == past and before["gaps"] and not after["gaps"] and
        after["count"] == 3 and after["latest"]["seq"] == 3 and reboot["latest"]["boot"] == "b"):
    sys.exit("Unexpected replay result")
