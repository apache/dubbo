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

"""Run native Dubbo business calls through the injected Istio grpc-agent."""

import argparse
import importlib.util
import json
import pathlib
import shutil
import subprocess
import tarfile
import tempfile
import time
import uuid

_spec = importlib.util.spec_from_file_location("native_runtime", pathlib.Path(__file__).with_name("native-runtime.py"))
runtime_bundle = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(runtime_bundle)
resolve_jar = runtime_bundle.resolve_jar

NAMESPACE = "dubbo-xds-native"
PODS = ("echo-v1", "echo-v2", "echo-client")


def run(kube, *args, timeout=60):
    command = kube + list(args)
    result = subprocess.run(command, text=True, capture_output=True, timeout=timeout)
    if result.returncode:
        # Kubectl errors describe resources; no kubeconfig or bootstrap payload is printed.
        raise RuntimeError(result.stderr.strip() or result.stdout.strip())
    return result.stdout


def rpc(kube, method="echo", protocol="tri", count=1, message="native-smoke", key="native-smoke", timeout=3000):
    name = uuid.uuid4().hex
    properties = ("method=" + method + "\nprotocol=" + protocol + "\ncount=" + str(count)
                  + "\nmessage=" + message + "\nkey=" + key + "\ntimeout=" + str(timeout) + "\n")
    with tempfile.TemporaryDirectory(prefix="native-xds-command-") as temporary:
        local = pathlib.Path(temporary) / (name + ".tmp")
        local.write_text(properties, encoding="utf-8")
        run(kube, "-n", NAMESPACE, "cp", str(local), "echo-client:/runtime/commands/" + name + ".tmp", "-c", "app")
    path = "/runtime/commands/" + name

    def execute(*args):
        return subprocess.run(kube + ["-n", NAMESPACE, "exec", "echo-client", "-c", "app", "--", *args],
                              text=True, capture_output=True, timeout=30)

    def lost_ack(result):
        return any(marker in result.stderr.lower() for marker in ("connection reset by peer", "unexpected eof"))

    # An exec stream can break after the command has run. Never publish a second
    # request. Only the app's atomic result file for this UUID proves completion.
    published = execute("mv", path + ".tmp", path + ".request")
    if published.returncode and not lost_ack(published):
        raise RuntimeError("Could not publish native RPC command")
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        result = execute("cat", path + ".json")
        if result.returncode == 0:
            response = json.loads(result.stdout)
            removed = execute("rm", path + ".json")
            if removed.returncode:
                if not lost_ack(removed):
                    raise RuntimeError("Could not remove native RPC result")
                check = execute("cat", path + ".json")
                if check.returncode == 0 or "No such file" not in check.stderr:
                    raise RuntimeError("Native RPC result removal unverified")
            return response
        if "No such file" not in result.stderr and not lost_ack(result):
            raise RuntimeError("Could not read native RPC result")
        time.sleep(1)
    raise TimeoutError("Native command did not finish: " + method + "/" + protocol)


def deploy(kube, bundle, timeout, recreate=False, upload_timeout=600, runtime_image=None):
    inventory = runtime_bundle.inventory(bundle)
    jar = bundle / inventory["application_jar"]
    measurements = {}
    with tempfile.TemporaryDirectory(prefix="native-xds-bundle-") as temporary:
        manifest = pathlib.Path(temporary) / "native-application.yaml"
        manifest.write_text(runtime_bundle.application_manifest(jar.name, runtime_image), encoding="utf-8")
        archive = pathlib.Path(temporary) / "bundle.tgz"
        if not runtime_image:
            with tarfile.open(archive, "w:gz") as output:
                output.add(jar, arcname=jar.name)
                output.add(bundle / "lib", arcname="lib")
        if recreate:
            print("Recreating the three owned native test Pods", flush=True)
            run(kube, "-n", NAMESPACE, "delete", "pod", *PODS, "--ignore-not-found=true")
        print("Applying native application resources", flush=True)
        run(kube, "apply", "-f", str(manifest))
        for pod in PODS:
            print("Preparing runtime bundle in " + pod, flush=True)
            run(kube, "-n", NAMESPACE, "wait", "--for=jsonpath={.status.phase}=Running", "pod/" + pod,
                "--timeout=" + str(timeout) + "s", timeout=timeout + 20)
            if runtime_image:
                actual = run(kube, "-n", NAMESPACE, "get", "pod", pod, "-o",
                             'jsonpath={.spec.containers[?(@.name=="app")].image}{" "}{.status.containerStatuses[?(@.name=="app")].imageID}').split()
                if len(actual) != 2 or actual[0] != runtime_image:
                    raise AssertionError("Missing or mismatched application image")
                measurements[pod] = {"image": runtime_image, "image_id": actual[1]}
                run(kube, "-n", NAMESPACE, "exec", pod, "-c", "app", "--", "sh", "-c", runtime_bundle.IMAGE_COPY)
            else:
                run(kube, "-n", NAMESPACE, "cp", str(archive), pod + ":/runtime/bundle.tgz", "-c", "app", timeout=upload_timeout)
                run(kube, "-n", NAMESPACE, "exec", pod, "-c", "app", "--", "tar", "xzf", "/runtime/bundle.tgz", "-C", "/runtime")
                run(kube, "-n", NAMESPACE, "exec", pod, "-c", "app", "--", "rm", "/runtime/bundle.tgz")
            output = run(kube, "-n", NAMESPACE, "exec", pod, "-c", "app", "--", "sha256sum",
                         *("/runtime/" + item["file"] for item in inventory["files"]))
            runtime_bundle.verify_runtime(output, inventory["files"])
            measurements.setdefault(pod, {})["measured_runtime_sha256"] = inventory["sha256"]
            if pod != "echo-client":
                run(kube, "-n", NAMESPACE, "exec", pod, "-c", "app", "--", "touch", "/runtime/bundle-ready")
                run(kube, "-n", NAMESPACE, "wait", "--for=condition=Ready", "pod/" + pod,
                    "--timeout=" + str(timeout) + "s", timeout=timeout + 20)
    run(kube, "-n", NAMESPACE, "exec", "echo-client", "-c", "app", "--", "touch", "/runtime/bundle-ready")
    run(kube, "-n", NAMESPACE, "wait", "--for=condition=Ready", "pod/echo-client",
        "--timeout=" + str(timeout) + "s", timeout=timeout + 20)
    return measurements


def main():
    parser = argparse.ArgumentParser(description="Light native SDK business smoke; retains its isolated test environment")
    parser.add_argument("--kubeconfig", required=True)
    parser.add_argument("--kubectl", default=shutil.which("kubectl") or "kubectl")
    parser.add_argument("--deploy", action="store_true")
    parser.add_argument("--runtime-image", type=runtime_bundle.pinned_image, help="Pinned native test image, registry/path@sha256:...")
    parser.add_argument("--recreate", action="store_true", help="Replace the three owned test Pods before deployment")
    parser.add_argument("--bundle", type=pathlib.Path)
    parser.add_argument("--timeout", type=int, default=180)
    parser.add_argument("--upload-timeout", type=int, default=600, help="Runtime bundle transfer timeout, 180-900 seconds")
    parser.add_argument("--output", type=pathlib.Path, required=True)
    options = parser.parse_args()
    if not 180 <= options.upload_timeout <= 900:
        parser.error("--upload-timeout must be between 180 and 900 seconds")
    if options.deploy and options.bundle is None:
        parser.error("--deploy requires --bundle")
    if options.runtime_image and not options.deploy:
        parser.error("--runtime-image requires --deploy")
    if options.recreate and not options.deploy:
        parser.error("--recreate requires --deploy")
    kube = [options.kubectl, "--kubeconfig", options.kubeconfig, "--request-timeout=30s"]
    report = {"namespace": NAMESPACE, "native_application": True, "cases": []}
    if options.deploy:
        report["pod_runtime_measurements"] = deploy(
            kube, options.bundle, options.timeout, options.recreate, options.upload_timeout, options.runtime_image)
    for method, protocol, count in (("echo", "tri", 8), ("async", "tri", 4), ("stream", "tri", 2),
                                    ("echo", "dubbo", 4), ("async", "dubbo", 2)):
        print("Checking " + method + "/" + protocol, flush=True)
        response = rpc(kube, method, protocol, count)
        report["cases"].append(response)
        options.output.parent.mkdir(parents=True, exist_ok=True)
        options.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        expected = count * (3 if method == "stream" else 1)
        if response.get("status") != "OK" or len(response.get("values", [])) != expected:
            raise AssertionError("Native smoke failed: " + json.dumps(response))
        if not all(value.startswith(("v1:", "v2:")) for value in response["values"]):
            raise AssertionError("Unexpected provider identity")
    diagnostics = rpc(kube, "inspect")
    report["diagnostics"] = diagnostics
    options.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    resources = diagnostics.get("resources", {})
    if diagnostics.get("connection") != "READY" or not resources:
        raise AssertionError("Native ADS diagnostics are not ready")
    if any(resource.get("status") != "ACKED" for resource in resources.values()):
        raise AssertionError("Native ADS resources are not all ACKED")
    report["status"] = "passed"
    options.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print("Native business smoke passed; environment retained in " + NAMESPACE, flush=True)


if __name__ == "__main__":
    main()
