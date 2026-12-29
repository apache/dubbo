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

"""Disposable native Istio hardening batch; never reuses a namespace or builds a bundle.

Requires PyYAML and kubectl. Supply --build-started-at from BEFORE a clean reactor
build: the app and every Dubbo dependency must be fresh. Third-party jars need not
be rebuilt. Hashes and the build/source assertion provide provenance, not a proof
that arbitrary user-supplied binaries correspond to a commit. No port-forward is
needed or allowed. Only public RPC diagnostics are collected, never credentials,
keys, bootstrap files, kubeconfig payloads, or container logs.
"""

import argparse
import ast
import base64
import copy
import hashlib
import http.client
import importlib.util
import json
import os
import pathlib
import re
import select
import shutil
import signal
import socket
import subprocess
import sys
import tarfile
import tempfile
import threading
import time
import types
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager


@contextmanager
def cleanup_signals(requests):
    """Defer repeated termination requests until cleanup/report persistence ends."""
    previous = {}

    def requested(signum, frame):
        requests.append(signum)

    try:
        if threading.current_thread() is threading.main_thread():
            for signum in (signal.SIGINT, signal.SIGTERM):
                previous[signum] = signal.signal(signum, requested)
        yield
    finally:
        for signum, handler in previous.items():
            signal.signal(signum, handler)

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[2]
_spec = importlib.util.spec_from_file_location("native_runtime", pathlib.Path(__file__).with_name("native-runtime.py"))
runtime_bundle = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(runtime_bundle)
PREFIX = "dubbo-xds-hardening-"
OWNER = "dubbo.apache.org/native-hardening-owner"
APPLICATION = runtime_bundle.APPLICATION
artifact = runtime_bundle.artifact
sha256 = runtime_bundle.sha256
CASES = ("smoke", "policy", "traffic", "inflight")
KINDS = {"ServiceAccount", "Service", "Pod", "PeerAuthentication", "AuthorizationPolicy",
         "DestinationRule", "VirtualService"}
SENSITIVE = re.compile(r"private.?key|bootstrap|credential|bearer|client.?key|token|authorization|secret|password|kubeconfig", re.I)
SENSITIVE_VALUE = re.compile(r"private.?key|bootstrap|credential|bearer|client.?key|token|secret|password|kubeconfig|authorization\s*[:=]", re.I)
RESOURCE_PATHS = {
    "pod": ("api/v1", "pods"), "service": ("api/v1", "services"),
    "serviceaccount": ("api/v1", "serviceaccounts"),
    "peerauthentication": ("apis/security.istio.io/v1", "peerauthentications"),
    "authorizationpolicy": ("apis/security.istio.io/v1", "authorizationpolicies"),
    "destinationrule": ("apis/networking.istio.io/v1", "destinationrules"),
    "virtualservice": ("apis/networking.istio.io/v1", "virtualservices"),
}
DNS_NAME = re.compile(r"[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?")
COMMAND_PATH = re.compile(r"/runtime/commands/([a-f0-9]{32})\.(tmp|request|json)")
HOLD_PATH = re.compile(r"/runtime/holds/(?:unary|stream|client-stream|bidi|denied|new-client-stream|new-bidi|recover-client-stream|recover-bidi)-[a-f0-9]{32}\.(json|release|claimed)")
SAFETY_ASSUMPTIONS = {
    "scope": "Only this run's Namespace and resources with UIDs captured from create responses.",
    "required": "Other subjects with write permissions must not rewrite/replace this run's unique Namespace "
                "or its Pods while the runner is operating. Public owner labels are not exclusive identity proof.",
    "exclusive_write_access_verified": False,
    "live_verified": False,
}
SAFETY_LIMITATIONS = {
    "pod_operations": "Kubernetes wait/cp/exec have no server Pod UID precondition. Preflight and postflight "
                      "detect observed replacement but cannot mathematically eliminate TOCTOU or undo prior effects.",
    "namespace_writes": "Namespaced create/patch/delete requests have no server Namespace UID precondition. "
                        "A Namespace replacement can receive a write before postflight rejects it. "
                        "Namespace deletion also cannot atomically precondition every member UID; "
                        "observed target collisions/replacements block cascading cleanup.",
    "ownership_guarantee": "No atomic ownership guarantee against malicious or concurrent administrators; "
                           "no global RBAC changes or unsafe mode. This contract is not live verification.",
    "live_verified": False,
}
# Ask the API printer only for public Pod fields used by legacy fixtures. In
# particular, never request annotations, env, mounts, bootstrap configuration,
# or termination messages. Values are Kubernetes JSON strings, quoted by Go.
POD_TEMPLATE = r'''{"metadata":{"name":{{printf "%q" .metadata.name}},"namespace":{{printf "%q" .metadata.namespace}},"uid":{{printf "%q" .metadata.uid}},"labels":{
{{$first := true}}{{range $k, $v := .metadata.labels}}{{if not $first}},{{end}}{{$first = false}}{{printf "%q" $k}}:{{printf "%q" $v}}{{end}}}},
"spec":{"serviceAccountName":{{printf "%q" .spec.serviceAccountName}},"restartPolicy":{{printf "%q" .spec.restartPolicy}},"containers":[
{{range $i, $c := .spec.containers}}{{if $i}},{{end}}{"name":{{printf "%q" $c.name}},"image":{{printf "%q" $c.image}},"resources":{"requests":{
{{$first := true}}{{range $k, $v := $c.resources.requests}}{{if not $first}},{{end}}{{$first = false}}{{printf "%q" $k}}:{{printf "%q" $v}}{{end}}},"limits":{
{{$first := true}}{{range $k, $v := $c.resources.limits}}{{if not $first}},{{end}}{{$first = false}}{{printf "%q" $k}}:{{printf "%q" $v}}{{end}}}}}{{end}}]},
"status":{"phase":{{if .status.phase}}{{printf "%q" .status.phase}}{{else}}""{{end}},"containerStatuses":[
{{range $i, $c := .status.containerStatuses}}{{if $i}},{{end}}{"name":{{printf "%q" $c.name}},"imageID":{{if $c.imageID}}{{printf "%q" $c.imageID}}{{else}}""{{end}},"containerID":{{if $c.containerID}}{{printf "%q" $c.containerID}}{{else}}""{{end}},"restartCount":{{if $c.restartCount}}{{$c.restartCount}}{{else}}0{{end}},"ready":{{if $c.ready}}true{{else}}false{{end}},"state":{
{{range $k, $v := $c.state}}{{printf "%q" $k}}:{}{{end}}}} {{end}}]}}'''




def public(value):
    """Defense in depth for report content, including imported partial reports."""
    if isinstance(value, dict):
        return {k: public(v) for k, v in value.items() if not SENSITIVE.search(str(k))}
    if isinstance(value, list):
        return [public(v) for v in value]
    if isinstance(value, str) and ("-----BEGIN" in value or SENSITIVE_VALUE.search(value)):
        return "[redacted]"
    return value


def version_policy(root=None):
    return runtime_bundle.version_policy(ROOT if root is None else root)


def inventory(bundle, build_started_at):
    if build_started_at is None:
        raise ValueError("--build-started-at must be a past Unix timestamp")
    return runtime_bundle.inventory(bundle, build_started_at, ROOT)


stage_bundle = runtime_bundle.stage_bundle


def load(name, cleanup_requests=None):
    """Load a case with deferred termination during restoration and deletion."""
    path = HERE / ("native-" + name + ".py")
    spec = importlib.util.spec_from_file_location("hardening_" + name, path)
    module = importlib.util.module_from_spec(spec)
    module._hardening_cleanup_signals = cleanup_signals
    module._hardening_termination_requests = [] if cleanup_requests is None else cleanup_requests

    class CleanupGuard(ast.NodeTransformer):
        def visit_Try(self, node):
            self.generic_visit(node)
            if node.finalbody:
                context = ast.Call(func=ast.Name(id="_hardening_cleanup_signals", ctx=ast.Load()),
                                   args=[ast.Name(id="_hardening_termination_requests", ctx=ast.Load())], keywords=[])
                node.finalbody = [ast.With(items=[ast.withitem(context_expr=context, optional_vars=None)], body=node.finalbody)]
            return node

    tree = CleanupGuard().visit(ast.parse(path.read_text(encoding="utf-8"), filename=str(path)))
    exec(compile(ast.fix_missing_locations(tree), str(path), "exec"), module.__dict__)
    return module


def render(namespace, owner, jar=None, runtime_image=None):
    import yaml
    jar = jar or APPLICATION + "-" + version_policy()["dubbo"] + ".jar"
    text = runtime_bundle.application_manifest(jar, runtime_image)
    text = re.sub(r"dubbo-xds-native(?![a-z0-9-])", namespace, text)
    documents = list(yaml.safe_load_all(text))
    namespaces = [doc for doc in documents if doc and doc.get("kind") == "Namespace"]
    if len(namespaces) != 1 or namespaces[0]["metadata"]["name"] != namespace:
        raise ValueError("Unexpected application namespace template")
    resources = [doc for doc in documents if doc and doc.get("kind") != "Namespace"]
    for resource in resources:
        validate_resource(resource, namespace)
        resource["metadata"].setdefault("labels", {})[OWNER] = owner
        if resource["kind"] in ("DestinationRule", "VirtualService"):
            resource["spec"]["exportTo"] = ["."]
    # JSON is a normal Kubernetes runtime manifest; never write the project template.
    return {"apiVersion": "v1", "kind": "List", "items": resources}


def validate_resource(resource, namespace):
    if resource.get("kind") == "List":
        if not resource.get("items"):
            raise ValueError("Empty resource list")
        for item in resource["items"]:
            validate_resource(item, namespace)
        return
    metadata = resource.get("metadata", {})
    if resource.get("kind") not in KINDS or metadata.get("namespace") != namespace:
        raise ValueError("Refusing a cluster-scoped or foreign namespace resource")
    if re.search(r"dubbo-xds-native(?![a-z0-9-])", json.dumps(resource)) or "dubbo-xds-test.svc" in json.dumps(resource):
        raise ValueError("Retained baseline reference in runtime resource")
    if resource["kind"] in ("DestinationRule", "VirtualService"):
        spec = resource["spec"]
        hosts = [spec.get("host")] if resource["kind"] == "DestinationRule" else spec.get("hosts", [])
        if not hosts or any(not h or not h.endswith("." + namespace + ".svc.cluster.local") for h in hosts):
            raise ValueError("Refusing routing policy outside this namespace")
        if spec.get("exportTo", ["."]) != ["."]:
            raise ValueError("Refusing exported routing policy")

    def scoped(value):
        if isinstance(value, dict):
            for key, item in value.items():
                if key == "host" and isinstance(item, str) and not item.endswith("." + namespace + ".svc.cluster.local"):
                    raise ValueError("Foreign route destination")
                if key == "principals" and any("cluster.local/ns/" + namespace + "/sa/" not in p for p in item):
                    raise ValueError("Foreign workload principal")
                scoped(item)
        elif isinstance(value, list):
            for item in value:
                scoped(item)

    scoped(resource)


class MetadataUnavailable(RuntimeError):
    """The proxy exhausted transient read attempts without returning object metadata."""


class IdentityConnection:
    """Use kubectl's authenticated transport for uncached, namespace-scoped metadata GETs."""

    def __init__(self, kube, namespace):
        self.kube, self.namespace = kube, namespace
        self.socket_path = None

    @contextmanager
    def open(self):
        resources = ["%s/namespaces/%s/%s/[a-z0-9][a-z0-9.-]*" % (re.escape(api), self.namespace, plural)
                     for api, plural in RESOURCE_PATHS.values()]
        paths = "^/(api/v1/namespaces/" + self.namespace + "|" + "|".join(resources) + ")$"
        with tempfile.TemporaryDirectory(prefix="xds-uid-", dir="/tmp") as private:
            path = pathlib.Path(private) / "api.sock"
            # No TCP listener, no kubeconfig parsing, no general-purpose API proxy.
            command = self.kube + ["proxy", "--unix-socket=" + str(path), "--accept-paths=" + paths,
                                   "--reject-methods=^(POST|PUT|DELETE|PATCH|CONNECT|OPTIONS|TRACE|HEAD)$"]
            process = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                       stderr=subprocess.DEVNULL, start_new_session=True)
            try:
                for _ in range(100):
                    if process.poll() is not None:
                        raise RuntimeError("kubectl metadata proxy exited")
                    if path.is_socket():
                        break
                    time.sleep(0.05)
                else:
                    raise TimeoutError("kubectl metadata proxy startup timed out")
                self.socket_path = str(path)
                yield self
            finally:
                self.socket_path = None
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()

    def get(self, kind=None, name=None):
        if kind is None:
            path = "/api/v1/namespaces/" + self.namespace
            name = self.namespace
        else:
            if kind not in RESOURCE_PATHS or not DNS_NAME.fullmatch(name):
                raise ValueError("Unexpected metadata target")
            api, plural = RESOURCE_PATHS[kind]
            path = "/" + api + "/namespaces/" + self.namespace + "/" + plural + "/" + name
        for attempt in range(3):
            try:
                status, data = self.request(path)
                if status == 404 and data.get("reason") == "NotFound" and data.get("details", {}).get("name") == name:
                    return None
                if status == 200:
                    m = data.get("metadata", {})
                    if (data.get("kind") != "PartialObjectMetadata" or m.get("name") != name
                            or (kind and m.get("namespace") != self.namespace)
                            or not m.get("uid") or not m.get("resourceVersion")):
                        raise AssertionError("Metadata identity not verified")
                    return {"uid": m["uid"], "resourceVersion": m["resourceVersion"],
                            "labels": {OWNER: m.get("labels", {}).get(OWNER)}}
                if status not in (429, 500, 502, 503, 504):
                    raise RuntimeError("Unexpected metadata response " + str(status))
            except (OSError, http.client.HTTPException):
                pass
            if attempt < 2:
                time.sleep(0.25 * (attempt + 1))
        raise MetadataUnavailable("Metadata read failed")

    def request(self, path):
        connection = http.client.HTTPConnection("localhost", timeout=15)
        with socket.socket(socket.AF_UNIX) as channel:
            channel.settimeout(15)
            channel.connect(self.socket_path)
            connection.sock = channel
            try:
                connection.request("GET", path, headers={
                    "Accept": "application/json;as=PartialObjectMetadata;g=meta.k8s.io;v=v1"})
                response = connection.getresponse()
                data = response.read()
                return response.status, json.loads(data) if response.status in (200, 404) else {}
            finally:
                connection.close()


# The application publishes results by atomic rename. Leave the result on the
# owned emptyDir until Pod cleanup so a lost exec response is recoverable.
RPC_ONCE = ('set -eu; cat > "$1.tmp"; echo "$2  $1.tmp" | sha256sum -c - >/dev/null; '
            'mv "$1.tmp" "$1.request"; n=0; while [ ! -f "$1.json" ]; do '
            'n=$((n+1)); [ "$n" -lt 400 ] || exit 75; sleep 0.05; done; cat "$1.json"')


# These two fixed programs run only on the isolated in-flight fixture. They
# accept one framed request at a time. No shell code or pathname comes from a
# payload. Requests are checksummed and replies are matched by UUID.
CONSUMER_LOOP = r'''set -eu
while read -r id checksum payload; do
  case "$id" in ''|*[!0-9a-f]*) exit 2;; esac
  [ "${#id}" -eq 32 ] || exit 2
  prefix=/runtime/commands/$id
  printf %s "$payload" | base64 -d > "$prefix.tmp"
  echo "$checksum  $prefix.tmp" | sha256sum -c - >/dev/null
  mv "$prefix.tmp" "$prefix.request"
  n=0
  while [ ! -f "$prefix.json" ]; do
    n=$((n+1)); [ "$n" -lt 400 ] || exit 75
    sleep 0.05
  done
  printf '%s ' "$id"
  cat "$prefix.json"
  printf '\n'
done'''

PROVIDER_LOOP = r'''set -eu
while read -r id token; do
  case "$token" in ''|*[!0-9a-z-]*) exit 2;; esac
  printf '%s ' "$id"
  cat "/runtime/holds/$token.json"
  printf '\n'
done'''


def exchange(process, key, payload):
    # One outstanding call per bound Pod. A broken channel never resubmits a call.
    process.stdin.write((key + " " + payload + "\n").encode("ascii"))
    process.stdin.flush()
    deadline = time.monotonic() + 30
    response = bytearray()
    while not response.endswith(b"\n"):
        remaining = deadline - time.monotonic()
        if remaining <= 0 or not select.select([process.stdout], [], [], remaining)[0]:
            raise TimeoutError("In-flight observation timed out")
        block = os.read(process.stdout.fileno(), 65536)
        if not block or len(response) + len(block) > 4 * 1024 * 1024:
            raise RuntimeError("Incomplete or oversized in-flight observation")
        response.extend(block)
    prefix, sep, data = response.partition(b" ")
    if not sep or prefix != key.encode("ascii"):
        raise AssertionError("Unexpected in-flight response identifier")
    return json.loads(data)


class Kubectl:
    """All imported kubectl paths (including direct subprocess calls) use this gate."""

    def __init__(self, options, namespace, owner):
        self.namespace, self.owner, self.uid = namespace, owner, None
        self.timeout = options.timeout
        self.upload_timeout = options.upload_timeout
        self.upload_workers = options.upload_workers
        self.kube = [options.kubectl, "--kubeconfig", str(options.kubeconfig), "--request-timeout=30s"]
        self.create_attempted = False
        self.create_state = "not-attempted"
        self.namespace_identity = None
        self.resource_uids = {}
        self.resource_creates = {}
        self.resource_collisions = set()
        self.identity_failures = []
        self.runtime_files = set()
        self.termination_requests = []
        self.cleaning = False
        self.command_failure = None
        self.rpc_json_rereads = 0
        self.metadata_fallbacks = 0
        self.identities = None
        self.channels = {}

    def record_command_failure(self, operation, stderr="", exit_code=None, timed_out=False):
        # Fixed vocabulary only: never retain argv, paths, server output or exception messages.
        if operation not in {"config", "get", "create", "delete", "patch", "exec", "cp", "wait"}:
            operation = "unknown"
        categories = (("no such file", "missing-file"), ("connection reset by peer", "connection-reset"),
                      ("unexpected eof", "unexpected-eof"), ("not found", "not-found"),
                      ("deadline exceeded", "deadline-exceeded"), ("timed out waiting", "condition-timeout"),
                      ("i/o timeout", "network-timeout"), ("tls handshake timeout", "tls-timeout"),
                      ("unable to connect to the server", "api-unreachable"), ("forbidden", "forbidden"),
                      ("failed to watch", "watch-failed"), ("lost connection", "connection-lost"),
                      ("permission denied", "permission-denied"))
        reason = "timeout" if timed_out else next((category for marker, category in categories
                                                   if marker in stderr.lower()), "command-failed")
        self.command_failure = {"operation": operation, "reason": reason}
        if exit_code is not None:
            self.command_failure["exit_code"] = exit_code

    def _request(self, command, operation, **kwargs):
        # Retry only failed reads, within their original budget. Never replay a write, an exec,
        # an empty GET, or any response that failed the caller's identity checks.
        if operation not in ("get", "wait"):
            return subprocess.run(command, **kwargs)
        deadline = time.monotonic() + kwargs["timeout"]
        for attempt in range(3):
            result = subprocess.run(command, **kwargs)
            if result.returncode == 0 or attempt == 2:
                return result
            error = (result.stderr or "").lower()
            if not any(marker in error for marker in (
                    "connection reset", "i/o timeout", "tls handshake timeout", "unexpected eof",
                    "context deadline exceeded", "client.timeout exceeded", "service unavailable",
                    "unable to connect to the server: eof", "http2: client connection lost",
                    "server was unable to return a response", "stream error:", "connection refused")):
                return result
            pause = 0.25 * (attempt + 1)
            if deadline - time.monotonic() <= pause:
                return result
            time.sleep(pause)
            kwargs["timeout"] = deadline - time.monotonic()
            if kwargs["timeout"] <= 0:
                return result

    def raw(self, *args, input=None, timeout=60):
        operation = args[2] if len(args) > 2 and args[0] == "-n" else args[0]
        try:
            result = self._request(self.kube + list(args), operation, input=input, text=True, capture_output=True,
                                    timeout=min(timeout, self.timeout + 20), start_new_session=self.cleaning)
        except subprocess.TimeoutExpired:
            self.record_command_failure(operation, timed_out=True)
            raise
        if result.returncode:
            self.record_command_failure(operation, result.stderr or "", result.returncode)
            # Never forward kubectl output/errors: they can include sensitive payloads.
            raise RuntimeError("kubectl failed (exit " + str(result.returncode) + ")")
        return result.stdout

    def current_namespace(self):
        if self.identities is not None:
            try:
                metadata = self.identities.get()
                return {"metadata": metadata} if metadata else None
            except MetadataUnavailable:
                # Only the transport failed. Repeat the same read via a fresh kubectl process.
                self.metadata_fallbacks += 1
        value = self.raw("get", "namespace", self.namespace, "--ignore-not-found=true", "-o", self.identity_template())
        return json.loads(value) if value.strip() else None

    def assert_owned(self):
        if self.identity_failures:
            raise AssertionError("Earlier postflight identity was unverified; refusing further access")
        self.verify_namespace(self.current_namespace())

    def verify_namespace(self, current):
        metadata = current.get("metadata", {}) if isinstance(current, dict) else {}
        if (self.uid is None or metadata.get("uid") != self.uid
                or metadata.get("labels", {}).get(OWNER) != self.owner):
            raise AssertionError("Namespace owner/UID changed; refusing access")

    def create_namespace(self):
        if self.current_namespace() is not None:
            raise ValueError("Namespace already exists; refusing reuse")
        manifest = {"apiVersion": "v1", "kind": "Namespace", "metadata": {
            "name": self.namespace, "labels": {OWNER: self.owner, "istio-injection": "enabled"}}}
        self.create_attempted = True
        self.create_state = "unknown"
        result = self.raw("create", "-f", "-", "-o", self.identity_template(), input=json.dumps(manifest))
        self.create_state = "acknowledged-unverified"
        self.namespace_identity = self.created_identity(result)
        self.uid = self.namespace_identity["uid"]
        self.create_state = "acknowledged"
        # A later GET may verify this response UID, but must never establish it.
        self.postflight(None, self.namespace, "namespace-create")

    def apply(self, kube, resource):
        if kube != self.kube:
            raise ValueError("Unexpected kubectl context")
        resource = copy.deepcopy(resource)
        items = resource.get("items", []) if resource.get("kind") == "List" else [resource]
        for item in items:
            item.setdefault("metadata", {}).setdefault("labels", {})[OWNER] = self.owner
            if item.get("kind") in ("DestinationRule", "VirtualService"):
                item["spec"].setdefault("exportTo", ["."])
        validate_resource(resource, self.namespace)
        # Never submit a List to apply: each create must fail atomically on a
        # name collision, and each update must carry server-side preconditions.
        for item in items:
            key = (item["kind"].lower(), item["metadata"].get("name", ""))
            if key[0] not in RESOURCE_PATHS or not DNS_NAME.fullmatch(key[1]):
                raise ValueError("Invalid resource write target")
            self.assert_owned()
            metadata = self.resource_metadata(*key)
            if key not in self.resource_uids:
                if metadata is not None:
                    self.resource_collisions.add(key)
                    raise AssertionError("Resource name already exists without a captured create UID; refusing adoption")
                if key in self.resource_creates:
                    raise AssertionError("Earlier create identity is unresolved; refusing another create")
                origin = self.resource_creates[key] = {"state": "unknown"}
                result = self.raw("-n", self.namespace, "create", "-f", "-", "-o", self.identity_template(),
                                  input=json.dumps(item))
                origin["state"] = "acknowledged-unverified"
                created = self.created_identity(result)
                origin.update(state="acknowledged", **created)
                self.resource_uids[key] = created["uid"]
                self.postflight(*key, "create")
            else:
                if metadata is None:
                    raise AssertionError("Previously owned resource disappeared; refusing recreation")
                self.remember_resource(*key, metadata)
                if "spec" not in item:
                    if item["kind"] != "ServiceAccount" or set(item) - {"apiVersion", "kind", "metadata"}:
                        raise ValueError("Unsupported resource update fields")
                    continue  # Existing ServiceAccount identity only; no secrets read or written.
                operations = self.spec_operations(item, metadata)
                command = self.kube + ["-n", self.namespace, "patch", *key, "--type=json", "-p", json.dumps(operations)]
                result = self.guarded_subprocess(command, _update=item)
                if result.returncode:
                    raise RuntimeError("Atomic resource update failed")

    @staticmethod
    def identity_template():
        # Only identity/owner/version fields, never Pod env or ServiceAccount secrets.
        return ('go-template={"metadata":{"uid":{{printf "%q" .metadata.uid}},'
                '"resourceVersion":{{printf "%q" .metadata.resourceVersion}},'
                '"labels":{"' + OWNER + '":{{if index .metadata.labels "' + OWNER + '"}}'
                '{{printf "%q" (index .metadata.labels "' + OWNER + '")}}{{else}}""{{end}}}}}')

    def created_identity(self, response):
        try:
            metadata = json.loads(response)["metadata"]
            if (not isinstance(metadata, dict)
                    or any(not isinstance(metadata.get(field), str) or not metadata[field].strip()
                           for field in ("uid", "resourceVersion"))
                    or not isinstance(metadata.get("labels"), dict)
                    or metadata["labels"].get(OWNER) != self.owner):
                raise ValueError("Missing create identity")
        except (ValueError, KeyError, TypeError):
            raise AssertionError("Create response identity unverified; no GET adoption or automatic recovery") from None
        return {"uid": metadata["uid"], "resourceVersion": metadata["resourceVersion"],
                "labels": {OWNER: self.owner}}

    def resource_metadata(self, kind, name):
        if self.identities is not None:
            try:
                return self.identities.get(kind, name)
            except MetadataUnavailable:
                self.metadata_fallbacks += 1
        value = self.raw("-n", self.namespace, "get", kind, name, "--ignore-not-found=true", "-o", self.identity_template())
        return json.loads(value)["metadata"] if value.strip() else None

    def remember_resource(self, kind, name, metadata):
        uid = metadata.get("uid") if isinstance(metadata, dict) else None
        previous = self.resource_uids.get((kind, name))
        if (not uid or previous is None or previous != uid
                or metadata.get("labels", {}).get(OWNER) != self.owner):
            raise AssertionError("Resource has no captured create UID or owner/UID changed; refusing access")
        return uid

    def postflight(self, kind, name, verb, absent_ok=False):
        # Detection only: these API requests cannot bind their Namespace UID;
        # wait/cp/exec also cannot bind the Pod UID. Never claim rollback/atomicity.
        try:
            if kind is None:
                self.assert_owned()
            else:
                self.owned_resource(kind, name, absent_ok=absent_ok)
        except BaseException as error:
            self.identity_failures.append({"verb": verb, "kind": kind or "namespace", "name": name,
                                           "error_type": type(error).__name__, "verified": False,
                                           "effects_rollback_verified": False})
            raise AssertionError("Postflight identity unverified; aborting access, prior effects cannot be rolled back") from None

    def spec_operations(self, resource, metadata):
        validate_resource(resource, self.namespace)
        if (resource.get("kind", "").lower() not in RESOURCE_PATHS or "spec" not in resource
                or set(resource) - {"apiVersion", "kind", "metadata", "spec"}
                or set(resource["metadata"]) - {"name", "namespace", "labels"}
                or resource["metadata"].get("labels", {}).get(OWNER) != self.owner):
            raise ValueError("Only a validated owned spec replacement is allowed")
        if not metadata.get("uid") or not metadata.get("resourceVersion"):
            raise AssertionError("Atomic update requires UID and resourceVersion")
        return [{"op": "test", "path": "/metadata/uid", "value": metadata["uid"]},
                {"op": "test", "path": "/metadata/resourceVersion", "value": metadata["resourceVersion"]},
                {"op": "replace", "path": "/spec", "value": resource["spec"]}]

    def owned_resource(self, kind, name, absent_ok=False):
        self.assert_owned()
        metadata = self.resource_metadata(kind, name)
        if metadata is None:
            if absent_ok:
                return None
            raise AssertionError("Owned resource disappeared")
        return self.remember_resource(kind, name, metadata)

    def delete_resource(self, kind, name, expected_uid=None, absent_ok=True):
        if kind not in RESOURCE_PATHS or not DNS_NAME.fullmatch(name):
            raise ValueError("Invalid resource deletion target")
        uid = self.owned_resource(kind, name, absent_ok=absent_ok)
        if uid is None:
            return ""
        if expected_uid is not None and uid != expected_uid:
            raise AssertionError("Resource changed before UID deletion")
        self.assert_owned()
        api, plural = RESOURCE_PATHS[kind]
        path = "/" + api + "/namespaces/" + self.namespace + "/" + plural + "/" + name
        deletion = {"apiVersion": "v1", "kind": "DeleteOptions", "preconditions": {"uid": uid}}
        try:
            return self.raw("delete", "--raw", path, "-f", "-", input=json.dumps(deletion))
        finally:
            self.postflight(None, self.namespace, "delete")

    def validate_exec(self, args, input_value):
        # Exact commands used by smoke/policy/traffic/inflight and this runner.
        # Shell is permitted only for these literal scripts, never arbitrary Java,
        # filesystem reads, env/proc, bootstrap or certificate/key diagnostics.
        if args == ["pilot-agent", "version"]:
            return
        if args in (["sh", "-c", "java -version 2>&1"],
                    ["sh", "-c", runtime_bundle.IMAGE_COPY],
                    ["sh", "-c", "tar xzf /runtime/bundle.tgz -C /runtime && rm /runtime/bundle.tgz"],
                    ["tar", "xzf", "/runtime/bundle.tgz", "-C", "/runtime"]):
            return
        if args and args[0] == "sha256sum" and self.runtime_files and set(args[1:]) == self.runtime_files and len(args[1:]) == len(self.runtime_files):
            return
        if args == ["touch", "/runtime/bundle-ready"] or args == ["rm", "/runtime/bundle.tgz"]:
            return
        if len(args) >= 2 and args[0] == "touch" and all(HOLD_PATH.fullmatch(p) and p.endswith(".release") for p in args[1:]):
            return
        if len(args) == 2 and args[0] == "cat" and (COMMAND_PATH.fullmatch(args[1]) or HOLD_PATH.fullmatch(args[1])) and args[1].endswith(".json"):
            return
        if len(args) == 2 and args[0] == "rm" and COMMAND_PATH.fullmatch(args[1]) and args[1].endswith(".json"):
            return
        if len(args) == 3 and args[0] == "mv" and COMMAND_PATH.fullmatch(args[1]) and args[1].endswith(".tmp") and args[2] == args[1][:-4] + ".request":
            return
        if len(args) == 4 and args[:3] == ["test", "!", "-e"] and HOLD_PATH.fullmatch(args[3]) and args[3].endswith((".json", ".claimed")):
            return
        if len(args) == 5 and args[:4] == ["sh", "-c", 'cat "$1"', "sh"] and COMMAND_PATH.fullmatch(args[4]) and args[4].endswith(".json"):
            return
        if len(args) == 5 and args[:4] == ["sh", "-c", 'test ! -e "$1.claimed" && test ! -e "$1.json"', "sh"] and HOLD_PATH.fullmatch(args[4] + ".json"):
            return
        if (len(args) == 6 and args[:4] == ["sh", "-c", RPC_ONCE, "sh"]
                and COMMAND_PATH.fullmatch(args[4] + ".tmp")):
            self.validate_properties(input_value)
            if args[5] != hashlib.sha256(input_value.encode()).hexdigest():
                raise ValueError("Command digest mismatch")
            return
        publish = ["sh", "-c", 'cat > "$1.tmp" && mv "$1.tmp" "$1.request"', "sh"]
        if len(args) == 5 and args[:4] == publish and COMMAND_PATH.fullmatch(args[4] + ".tmp"):
            self.validate_properties(input_value)
            return
        raise ValueError("Unsupported diagnostic/file command")

    @contextmanager
    def fixture_channel(self, pod):
        match = re.fullmatch(r"native-inflight-[a-f0-9]{12}-(client|server)", pod)
        if not match or pod in self.channels:
            raise ValueError("Invalid in-flight channel target")
        # A single exec is bound to one non-restarting container. Check this
        # exec's UID on entry and exit, and again before each mutation barrier.
        self.owned_resource("pod", pod)
        program = CONSUMER_LOOP if match[1] == "client" else PROVIDER_LOOP
        command = self.kube[:-1] + ["--request-timeout=300s", "-n", self.namespace, "exec", "-i",
                                   pod, "-c", "app", "--", "sh", "-c", program]
        try:
            with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.DEVNULL, start_new_session=True) as process:
                self.channels[pod] = process
                try:
                    yield
                finally:
                    self.channels.pop(pod)
                    try:
                        process.stdin.close()
                        if process.wait(timeout=10):
                            raise RuntimeError("In-flight exec stream failed")
                    finally:
                        if process.poll() is None:
                            process.kill()
        finally:
            self.postflight("pod", pod, "exec")

    def read_hold(self, pod, path):
        if (self.identity_failures or not pod.endswith("-server") or pod not in self.channels
                or not HOLD_PATH.fullmatch(path) or not path.endswith(".json")):
            raise ValueError("Invalid provider observation")
        return exchange(self.channels[pod], uuid.uuid4().hex, pathlib.PurePosixPath(path).stem)

    def rpc_once(self, kube, method="echo", protocol="tri", count=1, message="native-smoke", key="native-smoke",
                 timeout=3000, *, pod="echo-client", service=None):
        path = "/runtime/commands/" + uuid.uuid4().hex
        properties = ("method=" + method + "\nprotocol=" + protocol + "\ncount=" + str(count)
                      + "\nmessage=" + message + "\nkey=" + key + "\ntimeout=" + str(timeout) + "\n")
        if service is not None:
            properties += "service=" + service + "\n"
        digest = hashlib.sha256(properties.encode()).hexdigest()
        if pod in self.channels:
            if (kube != self.kube or self.identity_failures or not pod.endswith("-client")
                    or service != pod[:-7] + "." + self.namespace + ".svc.cluster.local"):
                raise AssertionError("Invalid in-flight consumer")
            self.validate_properties(properties)
            if method in ("hold-start", "hold-send") and key in ("unary", "native-test"):
                self.owned_resource("pod", pod)
            payload = digest + " " + base64.b64encode(properties.encode()).decode("ascii")
            return exchange(self.channels[pod], pathlib.PurePosixPath(path).name, payload)
        cmd = kube + ["-n", self.namespace, "exec"]
        target = [pod, "-c", "app", "--"]
        result = self.guarded_subprocess(cmd + ["-i"] + target + ["sh", "-c", RPC_ONCE, "sh", path, digest],
                                         input=properties, timeout=60)
        deadline = time.monotonic() + 90
        prefix, incomplete = "", 0
        while True:
            if not result.returncode:
                # A closed exec can return success with empty or truncated stdout. The Java
                # fixture publishes one immutable JSON file per UUID by renaming a temporary file.
                # Re-read that file only, never the command, and reject divergent observations.
                body = result.stdout
                if not body.startswith(prefix) and not prefix.startswith(body):
                    raise AssertionError("Inconsistent native RPC response")
                try:
                    value = json.loads(body)
                except json.JSONDecodeError:
                    if incomplete >= 2:
                        raise
                    prefix = max((prefix, body), key=len)
                    incomplete += 1
                    self.rpc_json_rereads += 1
                else:
                    if not isinstance(value, dict) or not body.startswith(prefix):
                        raise AssertionError("Invalid native RPC response")
                    return value
            elif result.stderr not in ("No such file", "connection reset by peer", "unexpected eof", "lost connection"):
                raise RuntimeError("Failed to execute native RPC")
            if time.monotonic() >= deadline:
                raise TimeoutError("Native RPC result not confirmed")
            time.sleep(0.5)
            result = self.guarded_subprocess(cmd + target + ["cat", path + ".json"], timeout=30)

    def validate_properties(self, value):
        if not isinstance(value, str):
            raise ValueError("Missing RPC properties")
        lines = value.splitlines()
        if any("=" not in line for line in lines):
            raise ValueError("Invalid RPC properties")
        props = dict(line.split("=", 1) for line in lines)
        if len(props) != len(lines) or set(props) not in ({"method", "protocol", "count", "message", "key", "timeout"},
                {"method", "protocol", "count", "message", "key", "timeout", "service"}):
            raise ValueError("Unexpected RPC properties")
        if props["method"] not in {"echo", "async", "stream", "inspect", "certificates", "admission", "hold-start", "hold-status", "hold-send", "hold-forget"} or props["protocol"] not in ("tri", "dubbo"):
            raise ValueError("Unexpected RPC method/protocol")
        if not props["count"].isdigit() or not 1 <= int(props["count"]) <= 800 or not props["timeout"].isdigit() or not 1 <= int(props["timeout"]) <= 180000:
            raise ValueError("Unbounded RPC properties")
        if any(not re.fullmatch(r"[a-zA-Z0-9:_.|/-]{1,256}", props[k]) for k in ("message", "key")):
            raise ValueError("Unexpected RPC message/key")
        if "service" in props and not re.fullmatch(r"native-inflight-[a-f0-9]{12}\." + re.escape(self.namespace) + r"\.svc\.cluster\.local", props["service"]):
            raise ValueError("Foreign RPC service")

    def _upload_parts(self, pod, archive, timeout):
        # Only reached after the bundle, destination and Pod UID checks in guarded_subprocess.
        # All parts share the original deadline. Never expose a general-purpose stdin/shell
        # exception to the imported runners.
        deadline = time.monotonic() + timeout
        size = archive.stat().st_size
        if not size:
            raise ValueError("Empty runtime archive")
        count = min(size, self.upload_workers)
        prefix = "/runtime/.bundle-" + uuid.uuid4().hex + "-"
        parts = [prefix + str(i) for i in range(count)]
        digest = sha256(archive)

        def execute(script, args, payload=None):
            self.owned_resource("pod", pod)
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise subprocess.TimeoutExpired("runtime upload", timeout)
            cmd = self.kube + ["-n", self.namespace, "exec"] + (["-i"] if payload is not None else [])
            cmd += [pod, "-c", "app", "--", "sh", "-c", script, "sh"] + args
            try:
                result = subprocess.run(cmd, input=payload, capture_output=True, timeout=remaining)
            finally:
                self.postflight("pod", pod, "exec")
            if result.returncode:
                self.record_command_failure("exec", (result.stderr or b"").decode(errors="replace"), result.returncode)
                raise RuntimeError("Runtime upload failed")

        def send(index):
            start, end = size * index // count, size * (index + 1) // count
            with archive.open("rb") as source:
                source.seek(start)
                payload = source.read(end - start)
            if len(payload) != end - start:
                raise ValueError("Runtime archive truncated")
            execute('cat > "$1"', [parts[index]], payload)

        with ThreadPoolExecutor(max_workers=count) as pool:
            list(pool.map(send, range(count)))
        execute('set -eu; expected="$1"; shift; cat "$@" > /runtime/bundle.tgz; '
                'echo "$expected  /runtime/bundle.tgz" | sha256sum -c -; rm "$@"', [digest] + parts)

    def guarded_subprocess(self, command, *, _update=None, **kwargs):
        if not isinstance(command, (list, tuple)) or any(not isinstance(a, str) for a in command) or list(command[:len(self.kube)]) != self.kube:
            raise ValueError("Unexpected command/context")
        if set(kwargs) - {"timeout", "input", "text", "capture_output"}:
            raise ValueError("Unsupported subprocess options")
        args = list(command[len(self.kube):])
        if len(args) < 3 or args[:2] != ["-n", self.namespace]:
            raise ValueError("All child commands must explicitly use the owned namespace")
        verb, tail = args[2], args[3:]
        kind = name = None
        if verb in ("get", "delete", "patch"):
            if len(tail) < 2 or tail[0] not in RESOURCE_PATHS or not DNS_NAME.fullmatch(tail[1]):
                raise ValueError("Expected one namespaced resource and one name")
            kind, name = tail[:2]
            flags = tail[2:]
            if verb == "get" and flags not in (["-o", "json"], ["-o", "name"],
                    ["--ignore-not-found=true", "-o", "json"], ["--ignore-not-found=true", "-o", "name"]):
                raise ValueError("Unsupported get shape")
            if verb == "delete" and flags not in ([], ["--ignore-not-found=true"], ["--wait=false"], ["--ignore-not-found=true", "--wait=false"]):
                raise ValueError("Unsupported delete shape")
            if verb == "patch":
                if len(flags) != 3 or flags[:2] != ["--type=json", "-p"]:
                    raise ValueError("Unsupported patch shape")
                operations = json.loads(flags[2])
                if _update is not None:
                    if (_update.get("kind", "").lower() != kind or _update.get("metadata", {}).get("name") != name
                            or not isinstance(operations, list) or len(operations) != 3):
                        raise ValueError("Atomic spec update target mismatch")
                elif (kind != "service" or not isinstance(operations, list) or len(operations) != 3
                        or any(not isinstance(op, dict) or set(op) != {"op", "path", "value"} for op in operations)
                        or [(op["op"], op["path"]) for op in operations] != [
                            ("test", "/metadata/uid"), ("test", "/spec/selector"), ("replace", "/spec/selector")]
                        or any(op["value"] not in ({"app": name}, {"app": name + "-unselected"}) for op in operations[1:])
                        or not re.fullmatch(r"native-inflight-[a-f0-9]{12}", name)):
                    raise ValueError("Only the owned in-flight Service selector patch is allowed")
        elif verb == "wait":
            if (len(tail) != 3 or tail[0] not in ("--for=condition=Ready", "--for=jsonpath={.status.phase}=Running")
                    or not tail[1].startswith("pod/") or not DNS_NAME.fullmatch(tail[1][4:])
                    or not re.fullmatch(r"--timeout=[1-9][0-9]*s", tail[2]) or int(tail[2][10:-1]) > self.timeout):
                raise ValueError("Unsupported bounded Pod wait")
            kind, name = "pod", tail[1][4:]
        elif verb == "cp":
            if len(tail) != 4 or tail[2:] != ["-c", "app"]:
                raise ValueError("Unsupported cp shape")
            local, remote = tail[:2]
            match = re.fullmatch(r"(?:(?P<ns>[a-z0-9-]+)/)?(?P<pod>[a-z0-9.-]+):(?P<path>/runtime/[^:]+)", remote)
            if not match or match["ns"] not in (None, self.namespace) or not DNS_NAME.fullmatch(match["pod"]) or ":" in local:
                raise ValueError("Foreign namespace/Pod copy endpoint")
            path = pathlib.Path(local)
            bundle_copy = match["path"] == "/runtime/bundle.tgz" and path.name == "bundle.tgz" and path.parent.name.startswith(("native-hardening-upload-", "native-inflight-", "native-xds-bundle-"))
            command_copy = COMMAND_PATH.fullmatch(match["path"]) and match["path"].endswith(".tmp") and path.name == pathlib.PurePosixPath(match["path"]).name and path.parent.name.startswith("native-xds-command-")
            if (not path.is_absolute() or path.is_symlink() or path.parent.is_symlink()
                    or not path.resolve().is_relative_to(pathlib.Path(tempfile.gettempdir()).resolve())
                    or not path.is_file() or not (bundle_copy or command_copy)):
                raise ValueError("Unsupported upload file/path")
            if command_copy:
                self.validate_properties(path.read_text(encoding="utf-8"))
            kind, name = "pod", match["pod"]
        elif verb == "exec":
            stdin = bool(tail and tail[0] == "-i")
            if stdin:
                tail = tail[1:]
            if len(tail) < 5 or not DNS_NAME.fullmatch(tail[0]) or tail[1] != "-c" or tail[2] not in ("app", "istio-proxy") or tail[3] != "--":
                raise ValueError("Unsupported exec shape")
            executable = tail[4:]
            if (tail[2] == "istio-proxy") != (executable == ["pilot-agent", "version"]):
                raise ValueError("Unexpected diagnostic container")
            publishing = len(executable) >= 3 and executable[2] in (RPC_ONCE, 'cat > "$1.tmp" && mv "$1.tmp" "$1.request"')
            if stdin != publishing or (kwargs.get("input") is not None) != publishing:
                raise ValueError("Unexpected exec stdin")
            self.validate_exec(executable, kwargs.get("input"))
            kind, name = "pod", tail[0]
        else:
            raise ValueError("Unsupported child verb")
        if _update is not None and verb != "patch":
            raise ValueError("Internal update requires the guarded patch path")
        if verb != "exec" and kwargs.get("input") is not None:
            raise ValueError("Unexpected child input")
        self.assert_owned()
        if verb == "delete":
            output = self.delete_resource(kind, name, absent_ok="--ignore-not-found=true" in flags)
            return subprocess.CompletedProcess(command, 0, output, "")
        uid = self.owned_resource(kind, name, absent_ok=verb == "get" and "--ignore-not-found=true" in flags)
        if uid is None:
            return subprocess.CompletedProcess(command, 0, "", "")
        if verb == "patch":
            if operations[0]["value"] != uid:
                raise AssertionError("Patch UID changed")
            if _update is not None:
                metadata = self.resource_metadata(kind, name)
                self.remember_resource(kind, name, metadata)
                if operations != self.spec_operations(_update, metadata):
                    raise AssertionError("Atomic update identity/version/fields changed")
                args.extend(["-o", "name"])
        if verb == "get" and kind in ("pod", "serviceaccount") and flags[-1] == "json":
            args[-1] = "go-template=" + POD_TEMPLATE if kind == "pod" else self.identity_template()
        command = self.kube + args
        # kubectl's HTTP timeout also terminates an active watch. Let the validated wait
        # bound the watch itself, keeping the independent process timeout as a backstop.
        if verb == "wait":
            command[len(self.kube) - 1] = "--request-timeout=" + tail[2][10:]
        # Only the validated runtime archive gets the larger transfer budget.
        # Command-file copies, exec, API calls and Pod waits keep their own bounds.
        limit = self.upload_timeout if verb == "cp" and bundle_copy else self.timeout + 20
        kwargs["timeout"] = min(kwargs.get("timeout", 60), limit)
        kwargs["text"], kwargs["capture_output"] = True, True
        kwargs["start_new_session"] = self.cleaning
        try:
            if verb == "cp" and bundle_copy and self.upload_workers > 1:
                self._upload_parts(name, path, kwargs["timeout"])
                result = subprocess.CompletedProcess(command, 0, "", "")
            else:
                result = self._request(command, verb, **kwargs)
            if result.returncode:
                self.record_command_failure(verb, result.stderr or "", result.returncode)
        except subprocess.TimeoutExpired:
            self.record_command_failure(verb, timed_out=True)
            raise
        finally:
            # Check even after a failed/timed-out command: effects may have occurred.
            self.postflight(kind, name, verb, absent_ok=verb == "get" and "--ignore-not-found=true" in flags)
        if result.returncode:
            stderr = result.stderr or ""
            safe = next((v for v in ("No such file", "connection reset by peer", "unexpected eof", "lost connection")
                         if v.lower() in stderr.lower()), "kubectl command failed")
            return subprocess.CompletedProcess(command, result.returncode, "", safe)
        if verb == "get":
            if not result.stdout.strip():
                if "--ignore-not-found=true" not in flags:
                    raise AssertionError("Owned resource disappeared while reading")
            elif flags[-1] == "json":
                self.remember_resource(kind, name, json.loads(result.stdout).get("metadata", {}))
            else:
                self.owned_resource(kind, name)  # A name-only result cannot establish identity.
        # Never propagate incidental stderr, even on a successful invocation.
        return subprocess.CompletedProcess(command, 0, result.stdout, "")

    def run(self, kube, *args, timeout=60):
        result = self.guarded_subprocess(kube + list(args), timeout=timeout)
        if result.returncode:
            raise RuntimeError("kubectl child command failed")
        return result.stdout

    def cleanup(self):
        with cleanup_signals(self.termination_requests):
            previous = self.cleaning
            self.cleaning = True
            try:
                return self._cleanup()
            finally:
                self.cleaning = previous

    def create_recovery(self):
        return ("Creation may still commit after this observation window. Namespace " + self.namespace
                + " has no captured create UID; a public owner label is not identity proof. "
                  "Manual recovery requires independent evidence of the original create UID, "
                  "a server UID-preconditioned deletion and verified absence. "
                  "Never adopt or delete a foreign/replaced namespace based on a GET or label alone.")

    def _cleanup(self):
        if not self.create_attempted:
            return {"verified": True, "action": "not-created", "namespace_absence_verified": False}
        current = self.current_namespace()
        if current is None and self.uid is None:
            # A failed/timed-out create can commit even AFTER this bounded
            # observation window. Absence without ever seeing our UID cannot
            # prove settlement; only an observed owned UID permits safe deletion.
            deadline = time.monotonic() + min(30, self.timeout)
            observations = 1
            while time.monotonic() < deadline:
                time.sleep(0.25)
                current = self.current_namespace()
                observations += 1
                if current is not None:
                    break
            if current is None:
                return {"verified": False, "action": "create-unobserved", "create_state": self.create_state,
                        "absence_observations": observations, "namespace_absence_verified": False,
                        "recovery": self.create_recovery()}
        if current is None:
            return {"verified": True, "action": "already-absent", "namespace_absence_verified": True}
        metadata = current["metadata"]
        if metadata.get("labels", {}).get(OWNER) != self.owner or (self.uid is not None and metadata["uid"] != self.uid):
            raise AssertionError("Refusing to clean up an unowned/replaced namespace")
        if self.uid is None:
            return {"verified": False, "action": "create-unverified", "create_state": self.create_state,
                    "namespace_absence_verified": False, "recovery": self.create_recovery()}
        # Cleanup may delete only the captured Namespace UID, even after a Pod
        # postflight failure has barred further workload access/restoration.
        self.verify_namespace(self.current_namespace())
        # Do not cascade-delete an observed collision/replacement inside our
        # Namespace. Check only this run's attempted targets, never global scope.
        targets = set(self.resource_creates) | set(self.resource_uids) | self.resource_collisions
        for key in sorted(targets):
            resource = self.resource_metadata(*key)
            if resource is not None:
                self.remember_resource(*key, resource)
        if targets:
            self.verify_namespace(self.current_namespace())
        deletion = {"apiVersion": "v1", "kind": "DeleteOptions", "preconditions": {"uid": self.uid}}
        self.raw("delete", "--raw", "/api/v1/namespaces/" + self.namespace, "-f", "-", input=json.dumps(deletion))
        deadline = time.monotonic() + self.timeout
        while time.monotonic() < deadline:
            current = self.current_namespace()
            if current is None:
                return {"verified": True, "action": "deleted", "uid": self.uid, "namespace_absence_verified": True}
            if current["metadata"]["uid"] != self.uid or current["metadata"].get("labels", {}).get(OWNER) != self.owner:
                raise AssertionError("Namespace changed while observing deletion")
            time.sleep(1)
        raise TimeoutError("Owned namespace deletion was not verified; no finalizer override attempted")


class Runner:
    def __init__(self, options):
        self.options = options
        self.runid = options.runid or uuid.uuid4().hex[:16]
        if not re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,39}[a-z0-9])?", self.runid):
            raise ValueError("--runid must be 1-41 lowercase DNS-label characters")
        self.namespace, self.owner = PREFIX + self.runid, uuid.uuid4().hex
        self.cluster = Kubectl(options, self.namespace, self.owner)
        self.directory = options.output.parent / (options.output.stem + "-" + self.runid)
        self.evidence = "live"
        self.report = {"runid": self.runid, "namespace": self.namespace, "owner": self.owner, "status": "running",
                       "evidence_class": self.evidence, "live_verified": False,
                       "safety_assumptions": copy.deepcopy(SAFETY_ASSUMPTIONS),
                       "safety_limitations": copy.deepcopy(SAFETY_LIMITATIONS),
                       "termination_requests": self.cluster.termination_requests,
                       "endpoint": options.expected_server, "selected_cases": list(options.cases), "stages": [],
                       "upload_workers": options.upload_workers if not options.runtime_image or options.overlay_xds_jar else 0,
                       "overlay_xds_jar": options.overlay_xds_jar,
                       "report_directory": str(self.directory),
                       "cleanup": {"verified": False}, "not-covered": [
                           "JWT authentication/authorization", "outlier ejection", "capacity/latency/availability SLO",
                           "plaintext/missing-certificate/wrong-principal security negatives",
                           "Istiod restart/upgrade, CA/root/key rotation", "long-duration soak and multi-node failover"]}
        if "smoke" not in options.cases:
            self.report["not-covered"].append("full baseline sync/async/server-stream/binary smoke")
        if "policy" not in options.cases:
            self.report["not-covered"].append("95/5 subset, LEAST_REQUEST, mTLS/RBAC recovery and route churn batch")
        if "traffic" not in options.cases:
            self.report["not-covered"].append("native-traffic complete 14-case deadline/retry/fault batch")
        if "inflight" not in options.cases:
            self.report["not-covered"].append("four-form old-call completion across EDS withdrawal and RBAC update")

    def linked(self, value):
        value = public(value)
        if self.cluster.identity_failures and value.get("status") == "passed":
            value.update(status="failed", error_type="PostflightIdentityUnverified")
        value.update({"runid": self.runid, "namespace": self.namespace,
                      "runtime_sha256": self.report.get("runtime", {}).get("sha256"),
                      "input_runtime_sha256": self.report.get("runtime", {}).get("sha256"),
                      "evidence_class": self.evidence,
                      "safety_assumptions": copy.deepcopy(SAFETY_ASSUMPTIONS),
                      "safety_limitations": copy.deepcopy(SAFETY_LIMITATIONS),
                      "identity_failures": copy.deepcopy(self.cluster.identity_failures),
                      "last_command_failure": copy.deepcopy(self.cluster.command_failure),
                      "rpc_json_rereads": self.cluster.rpc_json_rereads,
                      "metadata_fallbacks": self.cluster.metadata_fallbacks,
                      "namespace_create": {"state": self.cluster.create_state,
                                           "identity": copy.deepcopy(self.cluster.namespace_identity)},
                      "resource_creates": [{"kind": kind, "name": name, **copy.deepcopy(origin)}
                                           for (kind, name), origin in self.cluster.resource_creates.items()],
                      "resource_collisions": [{"kind": kind, "name": name}
                                              for kind, name in sorted(self.cluster.resource_collisions)],
                      "live_verified": self.evidence == "live" and value.get("status") == "passed"
                                       and not self.cluster.identity_failures})
        return value

    def write(self, path, value):
        # Each write is atomic; partial reports always have the same runtime/run identity.
        temporary = path.with_suffix(path.suffix + ".tmp")
        temporary.write_text(json.dumps(self.linked(value), indent=2) + "\n", encoding="utf-8")
        temporary.replace(path)

    def save(self):
        self.write(self.options.output, self.report)

    def modules(self):
        smoke, policy, traffic, inflight = (load(name, self.cluster.termination_requests) for name in CASES)

        @contextmanager
        def child_cleanup(requests):
            previous = self.cluster.cleaning
            with cleanup_signals(requests):
                self.cluster.cleaning = True
                try:
                    yield
                finally:
                    self.cluster.cleaning = previous

        for module in (smoke, policy, traffic, inflight):
            module._hardening_cleanup_signals = child_cleanup
        smoke.NAMESPACE = policy.NAMESPACE = self.namespace
        policy.HOST = "echo." + self.namespace + ".svc.cluster.local"
        policy.CLUSTER = "outbound|7070||" + policy.HOST
        policy.CDS = "type.googleapis.com/envoy.config.cluster.v3.Cluster:" + policy.CLUSTER
        policy.smoke = traffic.smoke = inflight.smoke = smoke
        traffic.policy = inflight.policy = policy
        inflight.PRINCIPAL = "spiffe://cluster.local/ns/" + self.namespace + "/sa/native-xds"
        self.cluster.runtime_files = {"/runtime/" + item["file"] for item in self.report["runtime"].get("files", [])}
        smoke.run = self.cluster.run
        if self.options.reuse_connections:
            smoke.rpc = self.cluster.rpc_once
            inflight._native_rpc = self.cluster.rpc_once
            inflight._fixture_channel = self.cluster.fixture_channel
            inflight._read_hold = self.cluster.read_hold
        policy.apply = self.cluster.apply
        inflight.EVIDENCE_CLASS = self.evidence
        inflight.runtime_inputs = lambda bundle, app: copy.deepcopy(self.report["runtime"])

        def inflight_delete(kube, kind, name, uid):
            if kube != self.cluster.kube:
                raise ValueError("Unexpected in-flight kubectl context")
            return self.cluster.delete_resource(kind, name, expected_uid=uid)

        inflight.delete_with_uid = inflight_delete

        def child_subprocess(command, **kwargs):
            # Internal spec updates are initiated only by apply, not by child
            # subprocess options. The original child verb/patch allowlist stays closed.
            if "_update" in kwargs:
                raise ValueError("Child commands cannot request internal spec updates")
            return self.cluster.guarded_subprocess(command, **kwargs)

        facade = types.SimpleNamespace(run=child_subprocess)
        smoke.subprocess = inflight.subprocess = facade
        runner = self

        class ReportPath(type(pathlib.Path())):
            def write_text(self, data, *args, **kwargs):
                if self.parent == runner.directory and self.suffix == ".json":
                    runner.write(pathlib.Path(self), json.loads(data))
                    return len(data)
                return super().write_text(data, *args, **kwargs)

        for module in (smoke, policy, traffic, inflight):
            module.pathlib = types.SimpleNamespace(Path=ReportPath)
        self.smoke, self.policy, self.traffic, self.inflight = smoke, policy, traffic, inflight

    def child(self, name, module, extra=()):
        output = self.directory / (name + ".json")
        self.write(output, {"status": "running", "cases": []})
        previous = sys.argv
        sys.argv = ["native-" + name, "--kubeconfig", str(self.options.kubeconfig), "--kubectl", self.options.kubectl,
                    "--timeout", str(self.options.timeout), "--output", str(output)] + list(extra)
        if module is self.smoke or module is self.inflight:
            sys.argv.extend(["--upload-timeout", str(self.options.upload_timeout)])
        if module is self.inflight and self.options.runtime_image:
            sys.argv.extend(["--runtime-image", self.options.runtime_image])
            if self.options.overlay_xds_jar:
                sys.argv.append("--overlay-xds-jar")
        try:
            module.main()
        except BaseException as error:
            value = json.loads(output.read_text())
            value.update(status="failed", error_type=type(error).__name__)
            self.write(output, value)
            raise
        finally:
            sys.argv = previous
        result = json.loads(output.read_text())
        if result.get("status") != "passed":
            raise AssertionError("Child did not verify its batch")
        return {"report": str(output), "status": result["status"], "case_count": len(result.get("cases", []))}

    def stage(self, name, operation):
        record = {"name": name, "status": "running", "started_at": time.time()}
        self.report["stages"].append(record)
        self.save()
        try:
            record["result"] = operation()
            if self.cluster.identity_failures:
                raise AssertionError("Postflight identity unverified; stage cannot pass")
            record["status"] = "passed"
        except BaseException as error:
            record.update(status="failed", error_type=type(error).__name__)
            # Record local source locations only. Never copy stderr, command arguments or exception messages.
            frame = error.__traceback__
            while frame:
                filename = pathlib.Path(frame.tb_frame.f_code.co_filename).name
                if filename in ("native-hardening.py", "native-runtime.py"):
                    record["failure_site"] = {"module": filename, "line": frame.tb_lineno}
                frame = frame.tb_next
            if self.cluster.command_failure is not None:
                record["last_command_failure"] = copy.deepcopy(self.cluster.command_failure)
            raise
        finally:
            record["finished_at"] = time.time()
            self.save()

    def preflight(self):
        endpoint = self.cluster.raw("config", "view", "--minify", "-o", "jsonpath={.clusters[0].cluster.server}").strip()
        if endpoint != self.options.expected_server:
            raise ValueError("Kubeconfig endpoint differs from the expected Kubernetes API server")
        # Read-only version check; no access to Istiod configuration, secrets or logs.
        images = self.cluster.raw("-n", "istio-system", "get", "deployment", "istiod", "-o",
                                  "jsonpath={.spec.template.spec.containers[*].image}").split()
        if not images or any(not re.search(r":1\.31\.1(?:@|$)", image) for image in images):
            raise ValueError("Expected the existing Istiod 1.31.1; refusing to alter it")
        self.report["istiod_images"] = images
        return {"endpoint_verified": True, "istiod_read_only": True}

    def deploy(self):
        self.cluster.assert_owned()
        jar = self.report["runtime"]["application_jar"]
        manifest = render(self.namespace, self.owner, jar, self.options.runtime_image)
        self.report["runtime_image"] = self.options.runtime_image
        self.cluster.apply(self.cluster.kube, manifest)
        with tempfile.TemporaryDirectory(prefix="native-hardening-upload-") as temporary:
            archive = pathlib.Path(temporary) / "bundle.tgz"
            if self.options.overlay_xds_jar:
                runtime_bundle.xds_overlay(self.bundle, self.report["runtime"], archive)
            elif not self.options.runtime_image:
                with tarfile.open(archive, "w:gz") as output:
                    output.add(self.bundle / jar, arcname=jar)
                    output.add(self.bundle / "lib", arcname="lib")
            for pod in self.smoke.PODS:
                if self.options.runtime_image:
                    data = self.policy.wait_for("running image in " + pod,
                        lambda: self.policy.get_object(self.cluster.kube, "pod", pod),
                        lambda item: item["status"].get("phase") == "Running" and any(
                            c.get("imageID") and "running" in c.get("state", {})
                            for c in item["status"].get("containerStatuses", []) if c["name"] == "app"),
                        self.options.timeout)
                    runtime_bundle.check_image(data, self.options.runtime_image)
                    self.cluster.run(self.cluster.kube, "-n", self.namespace, "exec", pod, "-c", "app", "--",
                                     "sh", "-c", runtime_bundle.IMAGE_COPY)
                else:
                    self.cluster.run(self.cluster.kube, "-n", self.namespace, "wait", "--for=jsonpath={.status.phase}=Running",
                                     "pod/" + pod, "--timeout=" + str(self.options.timeout) + "s", timeout=self.options.timeout + 20)
                if not self.options.runtime_image or self.options.overlay_xds_jar:
                    print("Uploading runtime bundle to " + pod, flush=True)
                    self.cluster.run(self.cluster.kube, "-n", self.namespace, "cp", str(archive), pod + ":/runtime/bundle.tgz",
                                     "-c", "app", timeout=self.options.upload_timeout)
                    self.cluster.run(self.cluster.kube, "-n", self.namespace, "exec", pod, "-c", "app", "--", "sh", "-c",
                                     "tar xzf /runtime/bundle.tgz -C /runtime && rm /runtime/bundle.tgz")
                self.verify_pod_bundle(pod)
                print("Verified runtime hashes in " + pod, flush=True)
                if pod != "echo-client":
                    self.start_pod(pod)
                    print("Application ready in " + pod, flush=True)
        self.start_pod("echo-client")
        print("Application ready in echo-client", flush=True)
        versions = {}
        for pod in self.smoke.PODS:
            data = self.policy.get_object(self.cluster.kube, "pod", pod)
            containers = {c["name"]: c["image"] for c in data["spec"]["containers"]}
            if "istio-proxy" not in containers:
                raise AssertionError("grpc-agent injection missing")
            if not re.search(r":1\.31\.1(?:@|$)", containers["istio-proxy"]):
                raise AssertionError("Injected agent is not the expected Istio 1.31.1 image")
            versions[pod] = {"uid": data["metadata"]["uid"], "images": containers,
                             "image_ids": {c["name"]: c.get("imageID") for c in data["status"]["containerStatuses"]}}
            # java -version writes to stderr; collect only this public version output.
            versions[pod]["jdk"] = self.cluster.run(self.cluster.kube, "-n", self.namespace, "exec", pod, "-c", "app", "--",
                                                    "sh", "-c", "java -version 2>&1").strip()
            versions[pod]["agent"] = self.cluster.run(self.cluster.kube, "-n", self.namespace, "exec", pod, "-c", "istio-proxy", "--",
                                                      "pilot-agent", "version").strip()
            if not versions[pod]["jdk"] or "1.31.1" not in versions[pod]["agent"]:
                raise AssertionError("JDK/agent runtime version observation missing or mismatched")
        self.report["pod_versions"] = versions
        result = {"manifest_sha256": hashlib.sha256(json.dumps(manifest, sort_keys=True).encode()).hexdigest(),
                  "delivery": "image+xds" if self.options.overlay_xds_jar else "image" if self.options.runtime_image else "upload",
                  "runtime_image": self.options.runtime_image,
                  "deployed_runtime_sha256": self.report["runtime"]["sha256"], "pod_hashes_verified": True}
        if not self.options.runtime_image:
            result["uploaded_runtime_sha256"] = result["deployed_runtime_sha256"]
        return result

    def verify_pod_bundle(self, pod):
        records = self.report["runtime"]["files"]
        paths = ["/runtime/" + item["file"] for item in records]
        expected = "".join(item["sha256"] + "  " + path + "\n" for item, path in zip(records, paths))
        reads = self.report.setdefault("runtime_hash_reads", {}).setdefault(pod, [])
        for attempt in range(3):
            output = self.cluster.run(self.cluster.kube, "-n", self.namespace, "exec", pod, "-c", "app", "--",
                                      "sha256sum", *paths)
            read = {"received_lines": len(output.splitlines()), "expected_files": len(records)}
            reads.append(read)
            try:
                actual = runtime_bundle.verify_runtime(output, records)
                read["status"] = "verified"
                break
            except AssertionError:
                # Retry only an incomplete prefix of the exact expected output, with fresh
                # owner/UID checks. A wrong hash, duplicate or unexpected path is terminal.
                truncated = len(output) < len(expected) and expected.startswith(output)
                read["status"] = "incomplete" if truncated else "mismatch"
                if not truncated or attempt == 2:
                    raise
        measured = [{"file": item["file"], "sha256": actual["/runtime/" + item["file"]],
                     "version": item["version"], "version_evidence": "hash-matched-" + item["identity_source"]}
                    for item in records]
        identity = [{k: entry[k] for k in ("file", "sha256")} for entry in measured]
        self.report.setdefault("pod_runtime_measurements", {})[pod] = {
            "files": measured, "measured_runtime_sha256": hashlib.sha256(json.dumps(identity, sort_keys=True).encode()).hexdigest(),
            "evidence_class": self.evidence, "live_verified": self.evidence == "live"}

    def start_pod(self, pod):
        self.cluster.run(self.cluster.kube, "-n", self.namespace, "exec", pod, "-c", "app", "--", "touch", "/runtime/bundle-ready")
        self.cluster.run(self.cluster.kube, "-n", self.namespace, "wait", "--for=condition=Ready", "pod/" + pod,
                         "--timeout=" + str(self.options.timeout) + "s", timeout=self.options.timeout + 20)

    def inspect(self):
        return self.smoke.rpc(self.cluster.kube, method="inspect")

    def call(self, **kwargs):
        return self.smoke.rpc(self.cluster.kube, **kwargs)

    def route(self, original, name, weights):
        value = copy.deepcopy(original)
        value["spec"]["http"] = [{"name": name, "route": [{"destination": {"host": self.policy.HOST,
            "port": {"number": 7070}, **({"subset": subset} if subset else {})}, "weight": weight}
            for subset, weight in weights]}]
        return value

    def wait_route(self, name):
        return self.policy.wait_for(name, self.inspect, lambda d: self.policy.ready(d) and any(
            r.get("name") == name for routes in d.get("accepted_routes", {}).values() for r in routes), self.options.timeout)

    def enhanced_policy(self):
        output = self.directory / "policy-enhanced.json"
        report = {"status": "running", "cases": [], "restored": False}

        def record(name, result):
            report["cases"].append({"name": name, "result": result})
            self.write(output, report)

        route = self.policy.configuration(self.policy.get_object(self.cluster.kube, "virtualservice", "echo"))
        cluster = self.policy.configuration(self.policy.get_object(self.cluster.kube, "destinationrule", "echo"))
        self.write(output, report)
        try:
            self.policy.apply(self.cluster.kube, self.route(route, "hardening-weighted", [("v1", 95), ("v2", 5)]))
            self.wait_route("hardening-weighted")
            weighted = self.call(count=800)
            record("95-5-subset", weighted)
            counts = Counter(v.split(":", 1)[0] for v in weighted.get("values", []))
            if not self.policy.successful(weighted, 800) or set(counts) != {"v1", "v2"} or not 8 <= counts["v2"] <= 72:
                raise AssertionError("95/5 routing outside the broad finite-sample acceptance band")
            record("95-5-observed-counts", {"counts": dict(counts), "sample_calls": 800, "accepted_v2_count": [8, 72],
                                           "scope": "Finite-sample sanity only; not an exact split or SLO"})
            updated = copy.deepcopy(cluster)
            triple = next(s for s in updated["spec"]["trafficPolicy"]["portLevelSettings"] if s["port"]["number"] == 7070)
            triple["loadBalancer"] = {"simple": "LEAST_REQUEST"}
            self.policy.apply(self.cluster.kube, updated)
            self.policy.apply(self.cluster.kube, self.route(route, "hardening-least-request", [(None, 100)]))
            self.wait_route("hardening-least-request")
            diagnostic = self.policy.wait_for("LEAST_REQUEST CDS", self.inspect, lambda d: self.policy.ready(d)
                and d.get("accepted_clusters", {}).get(self.policy.CLUSTER, {}).get("lb_policy") == "LEAST_REQUEST"
                and d.get("accepted_endpoints", {}).get(self.policy.CLUSTER, {}).get("endpoint_count") == 2, self.options.timeout)
            record("least-request-accepted", diagnostic)
            response = self.call(method="async", count=80)
            record("least-request-executed", response)
            if not self.policy.successful(response, 80) or {v.split(":", 1)[0] for v in response["values"]} != {"v1", "v2"}:
                raise AssertionError("LEAST_REQUEST did not execute real calls against both endpoints")
            self.mtls(record)
            self.business_deny(record)
            record("route-churn-short-load", self.churn(route))
        except BaseException as error:
            report.update(status="failed", error_type=type(error).__name__)
            raise
        else:
            report["status"] = "passed"
        finally:
            try:
                for resource in (cluster, route):
                    self.policy.apply(self.cluster.kube, resource)
                for kind, original in (("destinationrule", cluster), ("virtualservice", route)):
                    if self.policy.get_object(self.cluster.kube, kind, "echo")["spec"] != original["spec"]:
                        raise AssertionError("Enhanced baseline was not restored")
                self.policy.wait_for("restored ADS", self.inspect, self.policy.ready, self.options.timeout)
                restored = self.policy.wait_for("restored call", self.call, lambda r: self.policy.successful(r, 1), self.options.timeout)
                report["restored"] = True
                record("baseline-restored", restored)
            except BaseException as error:
                report.update(status="cleanup_failed", cleanup_error_type=type(error).__name__)
                raise
            finally:
                self.write(output, report)
        return {"report": str(output), "status": report["status"]}

    def mtls(self, record):
        snapshot = self.call(method="certificates")
        record("mtls-public-diagnostics", snapshot)
        principal = self.inflight.PRINCIPAL
        certificates = snapshot.get("certificates", {})
        connections = snapshot.get("connections", [])
        if (snapshot.get("connection") != "READY" or not certificates or any(
                not c.get("ready") or principal not in c.get("uri_sans", []) for c in certificates.values())):
            raise AssertionError("Native mTLS identity was not ready")
        protected = [c for c in connections if c.get("cluster") == self.policy.CLUSTER]
        if not protected or any(c.get("connectivity") != "READY" or c.get("tls", {}).get("ready") is not True
                or c["tls"].get("alpn") != "h2" or not c["tls"].get("local_leaf_sha256")
                or not c["tls"].get("peer_leaf_sha256") for c in protected):
            raise AssertionError("No verified real mTLS business channel")

    def business_deny(self, record):
        name = "hardening-business-deny-" + self.runid
        deny = {"apiVersion": "security.istio.io/v1", "kind": "AuthorizationPolicy",
                "metadata": {"name": name, "namespace": self.namespace, "labels": {OWNER: self.owner}},
                "spec": {"selector": {"matchLabels": {"app": "native-xds-echo"}}, "action": "DENY",
                         "rules": [{"to": [{"operation": {"ports": ["17070"], "paths": ["/org.apache.dubbo.xds.test.NativeEcho/*"]}}]}]}}
        if self.cluster.run(self.cluster.kube, "-n", self.namespace, "get", "authorizationpolicy", name,
                            "--ignore-not-found=true", "-o", "name").strip():
            raise AssertionError("Temporary DENY already exists")
        try:
            self.policy.apply(self.cluster.kube, deny)
            for method in ("echo", "async", "stream"):
                response = self.policy.wait_for("business DENY " + method, lambda m=method: self.call(method=m),
                    lambda r: r.get("status") == "RPC_ERROR" and r.get("errors") == {"PERMISSION_DENIED": 1}
                    and not r.get("values"), self.options.timeout)
                record("business-deny-" + method, response)
            binary = self.call(protocol="dubbo", count=4)
            record("binary-retained-during-business-deny", binary)
            if not self.policy.successful(binary, 4):
                raise AssertionError("Business DENY damaged binary traffic/discovery")
            record("discovery-retained-during-business-deny", self.policy.wait_for("discovery", self.inspect,
                   self.policy.ready, self.options.timeout))
        finally:
            current = self.cluster.run(self.cluster.kube, "-n", self.namespace, "get", "authorizationpolicy", name,
                                       "--ignore-not-found=true", "-o", "json")
            if current:
                if json.loads(current)["metadata"].get("labels", {}).get(OWNER) != self.owner:
                    raise AssertionError("Temporary DENY ownership changed")
                self.cluster.run(self.cluster.kube, "-n", self.namespace, "delete", "authorizationpolicy", name)
        for method in ("echo", "async", "stream"):
            count = 3 if method == "stream" else 1
            record("business-allow-restored-" + method, self.policy.wait_for("ALLOW " + method,
                lambda m=method: self.call(method=m), lambda r: self.policy.successful(r, count), self.options.timeout))

    def churn(self, original):
        """Concurrent real short RPC batches and bounded rapid VS updates, not a load SLO."""
        samples, updates, errors = [], [], []
        stop, started = threading.Event(), threading.Event()
        deadline = time.monotonic() + self.options.load_seconds
        output = self.directory / "route-churn.json"
        lock = threading.Lock()
        report = {"status": "running", "calls": samples, "updates": updates, "errors": errors}

        def save():
            with lock:
                self.write(output, report)

        def caller():
            try:
                while not stop.is_set() and time.monotonic() < deadline:
                    begin = time.monotonic()
                    started.set()
                    response = self.call(method="async", count=25, message="hardening-churn")
                    with lock:
                        samples.append({"start": begin, "end": time.monotonic(), "rpc": response})
                    save()
                    if not self.policy.successful(response, 25) or any(
                            v not in ("v1:hardening-churn", "v2:hardening-churn") for v in response.get("values", [])):
                        raise AssertionError("Churn produced failed/foreign RPCs")
            except BaseException as error:
                with lock:
                    errors.append(type(error).__name__)
                save()
                stop.set()

        thread = threading.Thread(target=caller, name="native-hardening-load", daemon=False)
        thread.start()
        try:
            if not started.wait(5):
                raise TimeoutError("Concurrent caller did not start")
            for index in range(self.options.churn_updates):
                if errors or time.monotonic() >= deadline:
                    raise TimeoutError("Churn exceeded its short-load budget")
                begin = time.monotonic()
                name = "hardening-churn-" + str(index)
                self.policy.apply(self.cluster.kube, self.route(original, name, [("v1" if index % 2 == 0 else "v2", 100)]))
                with lock:
                    updates.append({"name": name, "start": begin, "end": time.monotonic()})
                save()
                stop.wait(self.options.churn_interval)
        except BaseException as error:
            report.update(status="failed", error_type=type(error).__name__)
            raise
        finally:
            stop.set()
            # Legacy RPC polling is bounded (90s + one bounded exec/cp). Join before
            # any restoration/deletion; never leave calls operating on a deleted NS.
            thread.join()
            save()
        overlapping = [s for s in samples if any(s["start"] < u["end"] and s["end"] > u["start"] for u in updates)]
        if errors or not overlapping or sum(len(s["rpc"].get("values", [])) for s in overlapping) < 25:
            report["status"] = "failed"
            save()
            raise AssertionError("No successful real RPC batch overlapped route updates")
        try:
            self.wait_route(updates[-1]["name"])
            expected = ("v1" if (len(updates) - 1) % 2 == 0 else "v2") + ":native-smoke"
            self.policy.wait_for("final churn route executed", self.call,
                                 lambda r: self.policy.successful(r, 1) and r["values"] == [expected], self.options.timeout)
        except BaseException as error:
            report.update(status="failed", error_type=type(error).__name__)
            save()
            raise
        report.update(status="passed", overlapping_batches=len(overlapping))
        save()
        return {"report": str(output), "updates": len(updates), "overlapping_batches": len(overlapping),
                "rpc_values": sum(len(s["rpc"].get("values", [])) for s in samples), "capacity_slo": False}

    def execute(self):
        if not self.options.reuse_connections:
            return self._execute()
        with IdentityConnection(self.cluster.kube, self.namespace).open() as connection:
            self.cluster.identities = connection
            try:
                self.report["metadata_transport"] = "kubectl-unix-socket"
                self.report["command_transport"] = "single-exec"
                return self._execute()
            finally:
                self.cluster.identities = None

    def _execute(self):
        if self.options.output.exists() or self.directory.exists():
            raise ValueError("Report output/run directory already exists; refusing overwrite")
        self.options.output.parent.mkdir(parents=True, exist_ok=True)
        self.directory.mkdir()
        self.save()
        try:
            self.report["runtime"] = inventory(self.options.bundle, self.options.build_started_at)
            if self.options.source:
                self.report["source"] = {"user_assertion": self.options.source}
            else:
                root = HERE.parents[2]
                commit = subprocess.run(["git", "-C", str(root), "rev-parse", "HEAD"], text=True, capture_output=True, timeout=10)
                dirty = subprocess.run(["git", "-C", str(root), "status", "--porcelain", "--untracked-files=no"],
                                       text=True, capture_output=True, timeout=10)
                if commit.returncode or dirty.returncode:
                    raise ValueError("Cannot record baseline commit; supply --source")
                self.report["source"] = {"baseline_commit": commit.stdout.strip(), "tracked_worktree_dirty": bool(dirty.stdout.strip())}
            self.save()
            with tempfile.TemporaryDirectory(prefix="native-hardening-runtime-") as temporary:
                self.bundle = pathlib.Path(temporary) / "bundle"
                stage_bundle(self.options.bundle, self.bundle, self.report["runtime"])
                self.modules()
                self.stage("preflight", self.preflight)
                self.stage("namespace-create", lambda: (self.cluster.create_namespace() or {"uid": self.cluster.uid}))
                self.report["namespace_uid"] = self.cluster.uid
                self.stage("deploy-current-bundle", self.deploy)
                if "smoke" in self.options.cases:
                    self.stage("smoke", lambda: self.child("smoke", self.smoke))
                if "policy" in self.options.cases:
                    self.stage("policy", lambda: self.child("policy", self.policy))
                    self.stage("policy-enhanced", self.enhanced_policy)
                if "traffic" in self.options.cases:
                    self.stage("traffic", lambda: self.child("traffic", self.traffic))
                if "inflight" in self.options.cases:
                    for case in ("withdrawal", "rbac"):
                        self.stage("inflight-" + case, lambda c=case: self.child("inflight-" + c, self.inflight,
                            ["--bundle", str(self.bundle), "--case", c, "--all-streams"]))
                self.report["status"] = "passed"
        except BaseException as error:
            self.report.update(status="failed", error_type=type(error).__name__)
        finally:
            with cleanup_signals(self.cluster.termination_requests):
                try:
                    self.report["cleanup"] = self.cluster.cleanup()
                    if not self.report["cleanup"]["verified"]:
                        self.report.update(status="cleanup_failed")
                except BaseException as error:
                    self.report.update(status="cleanup_failed")
                    self.report["cleanup"] = {"verified": False, "error_type": type(error).__name__, "uid": self.cluster.uid}
                if self.cluster.termination_requests and self.report["status"] == "passed":
                    self.report.update(status="failed", error_type="TerminationRequested")
                self.report["finished_at"] = time.time()
                self.save()
        return 0 if self.report["status"] == "passed" and self.report["cleanup"]["verified"] else 1


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--kubeconfig", type=pathlib.Path, required=True)
    parser.add_argument("--expected-server", required=True, help="Exact Kubernetes API server URL authorized for this run")
    parser.add_argument("--kubectl", default=shutil.which("kubectl") or "kubectl")
    parser.add_argument("--bundle", type=pathlib.Path, required=True, help="Fresh target directory containing app jar + lib")
    parser.add_argument("--runtime-image", type=runtime_bundle.pinned_image, help="Pinned native test image, registry/path@sha256:...")
    parser.add_argument("--overlay-xds-jar", action="store_true", help="Replace only dubbo-xds in a pinned runtime image before full verification")
    parser.add_argument("--build-started-at", type=float, required=True, help="Unix timestamp captured before the clean reactor build")
    parser.add_argument("--source", help="Explicit user build/source assertion; otherwise record git baseline commit and dirty flag")
    parser.add_argument("--runid", help="Optional unique DNS suffix; existing namespaces are always rejected")
    parser.add_argument("--reuse-connections", action="store_true",
                        help="Reuse a private kubectl connection for fresh identity reads and combine command publication and polling")
    parser.add_argument("--cases", default=",".join(CASES), help="Comma-separated smoke,policy,traffic,inflight; default all")
    parser.add_argument("--timeout", type=int, default=180, help="Bounded startup/cleanup timeout, 1-300 seconds")
    parser.add_argument("--upload-timeout", type=int, default=600, help="Runtime bundle transfer timeout, 180-900 seconds")
    parser.add_argument("--upload-workers", type=int, choices=range(1, 9), default=1,
                        help="Use 2-8 concurrent checked archive parts per Pod instead of one kubectl cp")
    parser.add_argument("--load-seconds", type=int, default=30, help="Short route-churn dispatch budget, 5-60 seconds")
    parser.add_argument("--churn-updates", type=int, default=12, help="2-30 rapid route updates during calls")
    parser.add_argument("--churn-interval", type=float, default=0.2, help="0.05-1 seconds between route update completions")
    parser.add_argument("--output", type=pathlib.Path, required=True, help="New final/partial JSON path; sibling run directory stores child reports")
    options = parser.parse_args(argv)
    if not re.fullmatch(r"https://[^/@?#\s]+/?", options.expected_server):
        parser.error("--expected-server must be an HTTPS origin without credentials")
    if options.overlay_xds_jar and not options.runtime_image:
        parser.error("--overlay-xds-jar requires --runtime-image")
    if options.runtime_image and options.upload_workers != 1:
        parser.error("--upload-workers applies only to runtime uploads")
    selected = options.cases.split(",")
    if not selected or len(set(selected)) != len(selected) or any(c not in CASES for c in selected):
        parser.error("--cases must contain distinct smoke,policy,traffic,inflight names")
    options.cases = tuple(c for c in CASES if c in selected)
    if not 180 <= options.upload_timeout <= 900:
        parser.error("--upload-timeout must be between 180 and 900 seconds")
    if not 1 <= options.timeout <= 300 or not 5 <= options.load_seconds <= 60 or not 2 <= options.churn_updates <= 30 or not 0.05 <= options.churn_interval <= 1:
        parser.error("Timeout/load/churn settings outside bounded ranges")
    options.bundle = options.bundle.resolve()
    options.kubeconfig = options.kubeconfig.absolute()  # Never open or copy the kubeconfig.
    options.output = options.output.absolute()
    return options


def main(argv=None):
    options = parse_args(argv)
    previous = {}
    runner = None

    def interrupted(signum, frame):
        if runner is not None:
            runner.cluster.termination_requests.append(signum)
        raise KeyboardInterrupt("Interrupted")

    for signum in (signal.SIGTERM, signal.SIGINT):
        previous[signum] = signal.signal(signum, interrupted)
    try:
        runner = Runner(options)
        result = runner.execute()
        print(json.dumps({"status": runner.report["status"], "report": str(options.output), "runid": runner.runid,
                          "cleanup_verified": runner.report["cleanup"]["verified"]}))
        return result
    finally:
        for signum, handler in previous.items():
            signal.signal(signum, handler)


if __name__ == "__main__":
    sys.exit(main())
