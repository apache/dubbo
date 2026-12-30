#!/usr/bin/env python3
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements. See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership. The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License. You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied. See the License for the
# specific language governing permissions and limitations
# under the License.

"""Compare the accepted CDS, real Triple calls and the isolated Istiod receiver."""
import json
from pathlib import Path
import sys


def verify(directory):
    def report(name):
        return json.loads((directory / (name + ".json")).read_text())

    def metrics(name):
        lines = (directory / (name + ".prom")).read_text().splitlines()
        return {line.split()[0]: float(line.split()[1]) for line in lines if line.strip()}

    def check(matches, message):
        if not matches:
            raise ValueError(message)

    for phase, expected in (("off", "ABSENT"), ("on", "SELF"), ("rollback", "ABSENT")):
        snapshot = report(phase)
        cds = snapshot["accepted_clusters"]
        check(cds and all(cluster["lrs_server"] == expected for cluster in cds.values()),
              f"{phase} CDS differs from {expected}")
        check(snapshot["connection"] == "READY", f"{phase} ADS unavailable")
        check(report(phase + "-echo")["values"] == ["lrs-backend:" + phase], f"{phase} backend mismatch")
        if phase != "on":
            check(not snapshot["load_reporting"], f"{phase} has an active Dubbo reporter")
            check(not metrics(phase), f"{phase} has receiver metrics")
    check(report("successes")["values"] == ["lrs-backend:counted"] * 12, "success RPC values differ")
    check(report("errors")["errors"] == {"UNAVAILABLE": 3}, "error RPC statuses differ")
    cluster_name = "outbound|7070||echo.default.svc.cluster.local"
    route = report("before")["accepted_routes"][cluster_name][0]
    check("unavailable" in route["retry_on"].split(",") and route["num_retries"] == 2,
          "expected the Istiod default retry policy for unavailable")
    expected_errors = 3 * (1 + route["num_retries"])
    before, after = metrics("before"), metrics("after")
    client_before, client_after = report("before"), report("after")
    check("READY" in client_before["load_reporting"].values(), "LRS handshake failed")
    deltas = {}
    for suffix, field, count in (("issued_requests_total", "issued", 12 + expected_errors),
                                 ("successful_requests_total", "successful", 12),
                                 ("error_requests_total", "errors", expected_errors)):
        metric = "pilot_lrs_" + suffix
        delta = after[metric] - before[metric]
        client = sum(item[field] for item in client_after["load_stats"]) - sum(
            item[field] for item in client_before["load_stats"])
        check(delta == client == count, f"{field} expected {count}, Istiod {delta}, Dubbo {client}")
        deltas[field] = int(delta)
    check(after["pilot_lrs_reports_total"] > before["pilot_lrs_reports_total"], "no incremental report")
    check(after["pilot_lrs_requests_in_progress"] == 0, "in-flight gauge did not drain")
    check(after["pilot_lrs_dropped_requests_total"] == before["pilot_lrs_dropped_requests_total"], "unexpected drops")
    payload = report("provider-attempts")["values"][0]
    identity, observed = payload.split(":", 1)
    attempts = json.loads(observed)
    check(identity == "lrs-backend" and attempts["attempts"] == expected_errors, "provider attempt count differs")
    check([int(n or 0) for n in attempts["previous_attempts"]] == [0, 1, 2] * 3,
          "provider retry headers differ from the accepted RDS policy")

    check(report("held")["accepted_clusters"][cluster_name]["max_requests"] == 2, "CDS capacity differs")
    check(report("dropped")["errors"] == {"UNAVAILABLE": 1}, "overflow call succeeded or returned another status")
    for token in ("lrs-a", "lrs-b"):
        check(report(token + "-provider-active")["status"] == "ACTIVE", f"{token} did not reach the backend")
        terminal = report(token + "-end")
        check(terminal["status"] == "OK" and terminal["terminals"] == 1 and
              terminal["values"] == ["lrs-backend:hold:" + token], f"{token} did not complete once")

    for target, initial in client_before["targets"].items():
        final = report("drained")["targets"][target]
        for counter in ("metadata_successes", "metadata_failures"):
            check(initial[counter] == final[counter], f"{target} refreshed metadata during the measured calls")
    held, drained = metrics("held"), metrics("drained")
    check(held["pilot_lrs_requests_in_progress"] == 2 and drained["pilot_lrs_requests_in_progress"] == 0,
          "receiver in-flight gauge differs from held RPCs")
    check(sum(item["in_progress"] for item in report("held")["load_stats"]) == 2 and
          sum(item["in_progress"] for item in report("drained")["load_stats"]) == 0, "client in-flight gauge differs")
    for metric, expected in (("issued_requests_total", 2), ("successful_requests_total", 2),
                             ("error_requests_total", 0), ("dropped_requests_total", 1)):
        key = "pilot_lrs_" + metric
        check(drained[key] - after[key] == expected, f"hold and overflow phase changed {key} unexpectedly")
    check(sum(item["circuit_drops"] for item in report("drained")["load_stats"]) -
          sum(item["circuit_drops"] for item in report("after")["load_stats"]) == 1, "client drop count differs")
    deltas.update(provider_error_attempts=attempts["attempts"], peak_in_progress=2, circuit_drops=1)
    return deltas


if __name__ == "__main__":
    print(json.dumps(verify(Path(sys.argv[1])), sort_keys=True))
