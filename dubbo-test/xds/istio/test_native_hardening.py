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

"""Offline tests: no kubectl process, cluster connection, or existing bundle used."""

import copy
import importlib.util
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import time
import unittest
import zipfile
from unittest import mock

HERE = pathlib.Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("native_hardening", HERE / "native-hardening.py")
hardening = importlib.util.module_from_spec(spec)
spec.loader.exec_module(hardening)


class HardeningTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="test-native-hardening-")
        self.addCleanup(self.temporary.cleanup)
        self.root = pathlib.Path(self.temporary.name)
        self.policy = hardening.version_policy()
        self.revision, self.grpc = self.policy["dubbo"], self.policy["grpc"]
        self.jar = hardening.APPLICATION + "-" + self.revision + ".jar"
        self.options = hardening.parse_args([
            "--expected-server", "https://api.example.test:6443",
            "--kubeconfig", str(self.root / "never-read.yaml"), "--kubectl", "mock-kubectl",
            "--bundle", str(self.root / "bundle"), "--build-started-at", str(time.time() - 10),
            "--source", "offline fixture build", "--runid", "offline-01", "--output", str(self.root / "report.json")])
        self.runner = hardening.Runner(self.options)
        self.runner.evidence = "mock"
        self.runner.report["evidence_class"] = "mock"
        self.cluster = self.runner.cluster
        self.namespace = self.runner.namespace
        self.owner = self.runner.owner
        no_process = mock.patch.object(hardening.subprocess, "run", side_effect=AssertionError("Offline suite forbids real subprocesses"))
        no_process.start()
        self.addCleanup(no_process.stop)

    def namespace_object(self, uid="uid-1", owner=None):
        return {"metadata": {"name": self.namespace, "uid": uid, "resourceVersion": "1",
                             "labels": {hardening.OWNER: self.owner if owner is None else owner}}}

    def resource_identity(self, uid="resource-uid", owner=None, rv="1"):
        return {"uid": uid, "resourceVersion": rv,
                "labels": {hardening.OWNER: self.owner if owner is None else owner}}

    def init_reports(self):
        self.runner.directory.mkdir()
        self.runner.report["runtime"] = {"sha256": "runtime-fixture", "application_jar": self.jar}
        self.runner.modules()

    def make_jar(self, path, name, version=None, group="org.apache.dubbo", classpath=None):
        version = self.revision if version is None else version
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr("META-INF/maven/" + group + "/" + name + "/pom.properties",
                             "groupId=" + group + "\nartifactId=" + name + "\nversion=" + version + "\n")
            if classpath is not None:
                archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n"
                    "Main-Class: org.apache.dubbo.xds.test.NativeXdsApplication\nBuild-Jdk-Spec: 17\n"
                    "Class-Path: " + " ".join(classpath) + "\n")
            archive.writestr("fixture.class", b"offline-only")

    def make_bundle(self):
        bundle = self.options.bundle
        (bundle / "lib").mkdir(parents=True)
        for coordinate in self.policy["reactor_required_artifacts"]:
            group, name = coordinate.split(":")
            self.make_jar(bundle / "lib" / (name + "-" + self.revision + ".jar"), name, group=group)
        if "org.apache.dubbo:hessian-lite" in self.policy["external_managed_artifacts"]:
            version = self.policy["external_managed_artifacts"]["org.apache.dubbo:hessian-lite"]
            hessian = bundle / "lib" / ("hessian-lite-" + version + ".jar")
            self.make_jar(hessian, "hessian-lite", version)
            os.utime(hessian, (1, 1))  # Real external group/version, deliberately not a fresh reactor artifact.
        for name in self.policy["grpc_required_artifacts"]:
            self.make_jar(bundle / "lib" / (name + "-" + self.grpc + ".jar"), name, self.grpc, "io.grpc")
        self.refresh_manifest(bundle)
        return bundle

    def refresh_manifest(self, bundle):
        self.make_jar(bundle / self.jar, hardening.APPLICATION,
                      classpath=["lib/" + p.name for p in sorted((bundle / "lib").iterdir())])

    def test_render_rebinds_namespace_fqdn_principal_and_current_jar(self):
        template = HERE / "native-application.yaml"
        before = hardening.sha256(template)
        manifest = hardening.render(self.namespace, self.owner)
        self.assertEqual(hardening.sha256(template), before)
        self.assertFalse(any(item["kind"] == "Namespace" for item in manifest["items"]))
        self.assertEqual(len(manifest["items"]), 9)
        for item in manifest["items"]:
            self.assertEqual(item["metadata"]["namespace"], self.namespace)
            self.assertEqual(item["metadata"]["labels"][hardening.OWNER], self.owner)
            if item["kind"] in ("VirtualService", "DestinationRule"):
                self.assertEqual(item["spec"]["exportTo"], ["."])
            if item["kind"] == "Pod":
                self.assertIn("/runtime/" + self.jar, " ".join(item["spec"]["containers"][0]["command"]))
        serialized = json.dumps(manifest)
        self.assertIn("echo." + self.namespace + ".svc.cluster.local", serialized)
        self.assertIn("cluster.local/ns/" + self.namespace + "/sa/native-xds", serialized)
        self.assertNotIn("echo.dubbo-xds-native.svc", serialized)
        self.assertNotIn("ns/dubbo-xds-native/", serialized)
        self.assertIn("/runtime/" + self.jar, serialized)
        hardening.validate_resource(manifest, self.namespace)

    def test_rejects_foreign_cluster_scoped_and_exported_manifests(self):
        for resource in (
            {"kind": "Namespace", "metadata": {"name": self.namespace}},
            {"kind": "Pod", "metadata": {"name": "istiod", "namespace": "istio-system"}},
            {"kind": "Secret", "metadata": {"name": "anything", "namespace": self.namespace}},
            {"kind": "VirtualService", "metadata": {"name": "foreign", "namespace": self.namespace},
             "spec": {"hosts": ["echo.dubbo-xds-native.svc.cluster.local"]}},
            {"kind": "VirtualService", "metadata": {"name": "exported", "namespace": self.namespace},
             "spec": {"hosts": ["echo." + self.namespace + ".svc.cluster.local"], "exportTo": ["*"]}},
        ):
            with self.subTest(kind=resource["kind"]), self.assertRaises(ValueError):
                hardening.validate_resource(resource, self.namespace)

    def test_existing_namespace_is_never_reused_or_cleaned(self):
        with mock.patch.object(self.cluster, "raw", return_value=json.dumps(self.namespace_object(owner="other"))) as raw:
            with self.assertRaises(ValueError):
                self.cluster.create_namespace()
            self.assertFalse(self.cluster.create_attempted)
            self.assertTrue(self.cluster.cleanup()["verified"])
            self.assertEqual(raw.call_count, 1)
            self.assertNotIn("create", raw.call_args.args)

    def test_create_uses_create_stdin_and_establishes_uid(self):
        current = self.namespace_object()
        with mock.patch.object(self.cluster, "raw", side_effect=["", json.dumps(current), json.dumps(current)]) as raw:
            self.cluster.create_namespace()
        self.assertEqual(self.cluster.uid, "uid-1")
        self.assertEqual(self.cluster.namespace_identity, self.resource_identity(uid="uid-1"))
        create = raw.call_args_list[1]
        self.assertEqual(create.args, ("create", "-f", "-", "-o", self.cluster.identity_template()))
        self.assertEqual(json.loads(create.kwargs["input"])["metadata"]["labels"][hardening.OWNER], self.owner)
        self.assertTrue(self.cluster.create_attempted)

    def test_owner_and_uid_are_both_required(self):
        self.cluster.uid = "uid-1"
        self.cluster.create_attempted = True
        for current in (self.namespace_object(uid="replacement"), self.namespace_object(owner="other")):
            with mock.patch.object(self.cluster, "raw", return_value=json.dumps(current)) as raw:
                with self.assertRaises(AssertionError):
                    self.cluster.assert_owned()
                with self.assertRaises(AssertionError):
                    self.cluster.cleanup()
                self.assertTrue(all("delete" not in call.args for call in raw.call_args_list))

    def test_cleanup_uses_server_uid_precondition_and_verifies_absence(self):
        self.cluster.uid = "uid-1"
        self.cluster.create_attempted = True
        current = json.dumps(self.namespace_object())
        with mock.patch.object(self.cluster, "raw", side_effect=[current, current, "deleted", ""]) as raw:
            result = self.cluster.cleanup()
        self.assertTrue(result["verified"])
        self.assertTrue(result["namespace_absence_verified"])
        deletion = raw.call_args_list[2]
        self.assertEqual(deletion.args, ("delete", "--raw", "/api/v1/namespaces/" + self.namespace, "-f", "-"))
        self.assertEqual(json.loads(deletion.kwargs["input"])["preconditions"], {"uid": "uid-1"})

    def test_cleanup_never_recovers_ambiguous_create_from_public_owner_label(self):
        self.cluster.create_attempted = True
        self.cluster.create_state = "unknown"
        current = json.dumps(self.namespace_object())
        with mock.patch.object(self.cluster, "raw", return_value=current) as raw:
            result = self.cluster.cleanup()
        self.assertFalse(result["verified"])
        self.assertEqual(result["action"], "create-unverified")
        self.assertIn("independent evidence", result["recovery"])
        self.assertIsNone(self.cluster.uid)
        raw.assert_called_once()

    def test_cleanup_timeout_never_removes_finalizers(self):
        self.cluster.create_attempted = True
        self.cluster.uid = "uid-1"
        with mock.patch.object(self.cluster, "raw", return_value=json.dumps(self.namespace_object())) as raw, \
                mock.patch.object(hardening.time, "monotonic", side_effect=[0, 1000]):
            with self.assertRaises(TimeoutError):
                self.cluster.cleanup()
        self.assertFalse(any("patch" in call.args for call in raw.call_args_list))

    def test_apply_uses_stdin_and_private_export_scope(self):
        value = {"apiVersion": "networking.istio.io/v1", "kind": "VirtualService",
                 "metadata": {"name": "isolated", "namespace": self.namespace},
                 "spec": {"hosts": ["echo." + self.namespace + ".svc.cluster.local"]}}
        identity = self.resource_identity()
        with mock.patch.object(self.cluster, "assert_owned") as owned, \
                mock.patch.object(self.cluster, "resource_metadata", side_effect=[None, identity]), \
                mock.patch.object(self.cluster, "raw", return_value=json.dumps({"metadata": identity})) as raw:
            self.cluster.apply(self.cluster.kube, value)
        self.assertEqual(owned.call_count, 2)
        self.assertEqual(raw.call_args.args, ("-n", self.namespace, "create", "-f", "-", "-o", self.cluster.identity_template()))
        self.assertEqual(self.cluster.resource_uids[("virtualservice", "isolated")], "resource-uid")
        applied = json.loads(raw.call_args.kwargs["input"])
        self.assertEqual(applied["spec"]["exportTo"], ["."])
        self.assertEqual(applied["metadata"]["labels"][hardening.OWNER], self.owner)
        self.assertNotIn("exportTo", value["spec"])

    def test_child_gate_blocks_foreign_sensitive_unbounded_and_portforward_commands(self):
        bad = [
            ["-n", "dubbo-xds-native", "get", "pod", "echo-client"],
            ["-n", self.namespace, "get", "namespace", self.namespace],
            ["-n", self.namespace, "get", "nodes"],
            ["-n", self.namespace, "get", "secrets"],
            ["-n", self.namespace, "get", "pod", "x", "--namespace=istio-system"],
            ["-n", self.namespace, "get", "pod", "x", "--server=https://other"],
            ["-n", self.namespace, "get", "pod", "x", "--request-timeout=0"],
            ["-n", self.namespace, "delete", "pod", "x", "--raw=/api/whatever"],
            ["-n", self.namespace, "port-forward", "pod/echo-client", "0:7070", "--address=0.0.0.0"],
            ["-n", self.namespace, "port-forward", "pod/echo-client", "0:7070", "--address=127.0.0.1"],
            ["-n", self.namespace, "exec", "echo-client", "--", "cat", "/etc/istio/bootstrap.json"],
            ["-n", self.namespace, "exec", "echo-client", "--", "cat", "/etc/key/private-key.pem"],
        ]
        with mock.patch.object(hardening.subprocess, "run") as run:
            for args in bad:
                with self.subTest(args=args), self.assertRaises(ValueError):
                    self.cluster.guarded_subprocess(self.cluster.kube + args)
        run.assert_not_called()

    def test_child_gate_checks_owner_bounds_timeout_and_redacts_errors(self):
        command = self.cluster.kube + ["-n", self.namespace, "wait", "--for=condition=Ready", "pod/echo-client", "--timeout=180s"]
        completed = subprocess.CompletedProcess(command, 1, "credential data", "private_key=secret")
        self.cluster.resource_uids[("pod", "echo-client")] = "resource-uid"
        with mock.patch.object(self.cluster, "assert_owned") as owned, \
                mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()) as identity, \
                mock.patch.object(hardening.subprocess, "run", return_value=completed) as run:
            result = self.cluster.guarded_subprocess(command, timeout=9999)
        self.assertEqual(owned.call_count, 3)
        self.assertEqual(identity.call_args_list, [mock.call("pod", "echo-client")] * 2)
        self.assertEqual(run.call_args.kwargs["timeout"], self.options.timeout + 20)
        self.assertIn("--request-timeout=180s", run.call_args.args[0])
        self.assertIn("--request-timeout=30s", self.cluster.kube)
        self.assertEqual(result.stdout, "")
        self.assertEqual(result.stderr, "kubectl command failed")
        self.assertEqual(self.cluster.command_failure,
                         {"operation": "wait", "reason": "command-failed", "exit_code": 1})

    def test_raw_failure_report_retains_only_fixed_command_categories(self):
        failure = subprocess.CompletedProcess([], 1, "credential payload", "unexpected EOF token=private-value")
        with mock.patch.object(hardening.subprocess, "run", return_value=failure):
            with self.assertRaises(RuntimeError):
                self.runner.stage("fixture-upload", lambda: self.cluster.raw("cp", "private-path"))
        report = json.loads(self.options.output.read_text())
        expected = {"operation": "cp", "reason": "unexpected-eof", "exit_code": 1}
        self.assertEqual(report["stages"][-1]["last_command_failure"], expected)
        self.assertEqual(report["last_command_failure"], expected)
        self.assertNotIn("private-value", json.dumps(report))
        self.assertNotIn("private-path", json.dumps(report))
        self.assertNotIn("credential payload", json.dumps(report))

    def test_command_timeout_report_never_copies_exception_arguments_or_output(self):
        failure = subprocess.TimeoutExpired(["private-path"], 1, output="secret-output", stderr="secret-error")
        with mock.patch.object(hardening.subprocess, "run", side_effect=failure):
            with self.assertRaises(subprocess.TimeoutExpired):
                self.cluster.raw("get", "private-resource")
        self.assertEqual(self.cluster.command_failure, {"operation": "get", "reason": "timeout"})

    def test_identity_connection_requires_fresh_scoped_metadata_on_each_read(self):
        connection = hardening.IdentityConnection(self.cluster.kube, self.namespace)
        self.cluster.identities = connection
        self.cluster.uid = "ns-id"
        self.cluster.resource_uids["pod", "echo-client"] = "pod-id"

        def reply(uid="pod-id", namespace=self.namespace):
            metadata = self.resource_identity(uid)
            metadata.update(name="echo-client", namespace=namespace, annotations={"ignored": "sensitive"})
            return 200, {"kind": "PartialObjectMetadata", "metadata": metadata}

        ns = (200, {"kind": "PartialObjectMetadata",
                    "metadata": dict(self.resource_identity("ns-id"), name=self.namespace)})
        with mock.patch.object(connection, "request", side_effect=[ns, reply(), ns, reply("replaced")]) as get:
            self.assertEqual(self.cluster.owned_resource("pod", "echo-client"), "pod-id")
            with self.assertRaises(AssertionError):
                self.cluster.postflight("pod", "echo-client", "exec")
            paths = [c.args[0] for c in get.call_args_list]
            root = "/api/v1/namespaces/" + self.namespace
            self.assertEqual(paths, [root, root + "/pods/echo-client"] * 2)
        self.assertTrue(self.cluster.identity_failures)
        with mock.patch.object(connection, "request", return_value=reply()) as get:
            self.assertEqual(connection.get("pod", "echo-client"), self.resource_identity("pod-id"))
            for kind, name in (("pod", "../escape"), ("secret", "x")):
                with self.assertRaises(ValueError):
                    connection.get(kind, name)
            self.assertEqual(get.call_count, 1)
        for response in (reply(namespace="elsewhere"), (200, {"kind": "Pod"})):
            with mock.patch.object(connection, "request", return_value=response) as get, self.assertRaises(AssertionError):
                connection.get("pod", "echo-client")
            self.assertEqual(get.call_count, 1)

    def test_identity_connection_distinguishes_not_found_from_failed_lookup(self):
        conn = hardening.IdentityConnection(self.cluster.kube, self.namespace)
        missing = {"reason": "NotFound", "details": {"name": "echo-client"}}
        with mock.patch.object(conn, "request", side_effect=[(503, {}), (404, missing)]), mock.patch.object(time, "sleep"):
            self.assertIsNone(conn.get("pod", "echo-client"))
        for status in (403, 404):
            with mock.patch.object(conn, "request", return_value=(status, {})) as get, self.assertRaises(RuntimeError):
                conn.get("pod", "echo-client")
            self.assertEqual(get.call_count, 1)

    def test_transient_metadata_failure_rechecks_both_uids_via_direct_reads_only(self):
        self.cluster.uid = "ns-id"
        self.cluster.resource_uids["pod", "echo-client"] = "pod-id"
        conn = self.cluster.identities = hardening.IdentityConnection(self.cluster.kube, self.namespace)
        def identity(uid):
            return json.dumps({"metadata": self.resource_identity(uid)})

        with mock.patch.object(conn, "request", return_value=(503, {})), mock.patch.object(time, "sleep"), \
                mock.patch.object(self.cluster, "raw", side_effect=[identity("ns-id"), identity("pod-id")]) as raw:
            self.cluster.postflight("pod", "echo-client", "exec")
            self.assertEqual(self.cluster.metadata_fallbacks, 2)
            self.assertEqual(raw.call_args_list[0].args[:3], ("get", "namespace", self.namespace))
            self.assertEqual(raw.call_args_list[1].args[:5], ("-n", self.namespace, "get", "pod", "echo-client"))
        for response in [(403, {}), (200, {"kind": "Pod"}), (404, {"reason": "NotFound"})]:
            with mock.patch.object(conn, "request", return_value=response), mock.patch.object(self.cluster, "raw") as raw:
                with self.assertRaises((RuntimeError, AssertionError)):
                    self.cluster.assert_owned()
                raw.assert_not_called()
        with mock.patch.object(conn, "request", side_effect=TimeoutError()), mock.patch.object(time, "sleep"), \
                mock.patch.object(self.cluster, "raw", side_effect=[identity("ns-id"), identity("replacement")]):
            with self.assertRaises(AssertionError):
                self.cluster.postflight("pod", "echo-client", "exec")
        self.assertTrue(self.cluster.identity_failures)

    def test_combined_rpc_validates_checksum_and_never_republishes_after_reset(self):
        self.options.reuse_connections = True
        self.init_reports()
        self.cluster.resource_uids["pod", "echo-client"] = "resource-uid"
        results = [subprocess.CompletedProcess([], 1, "", "connection reset by peer"),
                   subprocess.CompletedProcess([], 0, '{"status":"OK"}', "")]
        with mock.patch.object(self.cluster, "assert_owned"), mock.patch.object(time, "sleep"), \
                mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()), \
                mock.patch.object(subprocess, "run", side_effect=results) as run:
            self.assertEqual(self.runner.smoke.rpc(self.cluster.kube)["status"], "OK")
        publish, observe = run.call_args_list
        cmd = publish.args[0]
        self.assertIn(hardening.RPC_ONCE, cmd)
        self.assertEqual(observe.args[0][-2:], ["cat", cmd[-2] + ".json"])
        args = cmd[cmd.index("--") + 1:]
        with self.assertRaises(ValueError):
            self.cluster.validate_exec(args, publish.kwargs["input"].replace("method=echo", "method=async"))
        with self.assertRaises(ValueError):
            self.cluster.validate_exec(args[:-2] + ["/tmp/other", args[-1]], publish.kwargs["input"])

    def test_combined_rpc_recovers_only_the_same_result_after_truncated_success(self):
        for bodies, expected in ((["", '{"status":"', '{"status":"OK"}'], "OK"),
                                 (['{"status":"X', '{"status":"OK"}'], AssertionError),
                                 (["", "", ""], json.JSONDecodeError),
                                 (["[]"], AssertionError)):
            replies = [subprocess.CompletedProcess([], 0, body, "") for body in bodies]
            with self.subTest(expected=expected), mock.patch.object(time, "sleep"), \
                    mock.patch.object(self.cluster, "guarded_subprocess", side_effect=replies) as run:
                if expected == "OK":
                    self.assertEqual(self.cluster.rpc_once(self.cluster.kube)["status"], "OK")
                else:
                    with self.assertRaises(expected):
                        self.cluster.rpc_once(self.cluster.kube)
                self.assertEqual(run.call_count, len(bodies))
                command = run.call_args_list[0].args[0]
                self.assertIn(hardening.RPC_ONCE, command)
                for read in run.call_args_list[1:]:
                    self.assertEqual(read.args[0][-2:], ["cat", command[-2] + ".json"])
                    self.assertNotIn("input", read.kwargs)

    def test_bound_inflight_channels_only_accept_own_target_and_hold_names(self):
        pod = "native-inflight-" + "a" * 12
        host = pod + "." + self.namespace + ".svc.cluster.local"
        client, provider = pod + "-client", pod + "-server"
        with mock.patch.object(self.cluster, "owned_resource") as pre, \
                mock.patch.object(self.cluster, "postflight") as post, \
                mock.patch.object(subprocess, "Popen") as process, \
                mock.patch.object(hardening, "exchange", return_value={"status": "OK"}) as exchange:
            process.return_value.__enter__.return_value.wait.return_value = 0
            with self.assertRaises(ValueError), self.cluster.fixture_channel("echo-client"):
                self.fail("Unscoped channel")
            with self.cluster.fixture_channel(client), self.cluster.fixture_channel(provider):
                self.cluster.rpc_once(self.cluster.kube, pod=client, service=host)
                with self.assertRaises(AssertionError):
                    self.cluster.rpc_once(self.cluster.kube, pod=client, service="other." + host)
                with self.assertRaises(ValueError):
                    self.cluster.rpc_once(self.cluster.kube, method="bad", pod=client, service=host)
                with self.assertRaises(ValueError):
                    self.cluster.read_hold(provider, "/runtime/holds/../other.json")
                self.cluster.read_hold(provider, "/runtime/holds/stream-" + "b" * 32 + ".json")
            self.assertEqual(exchange.call_count, 2)
            self.assertEqual([c.args[0][-1] for c in process.call_args_list],
                             [hardening.CONSUMER_LOOP, hardening.PROVIDER_LOOP])
            self.assertEqual(pre.call_count, 2)
            self.assertEqual(post.call_count, 2)
            self.assertFalse(self.cluster.channels)

    def test_bound_inflight_response_rejects_truncation_and_wrong_uuid(self):
        for chunk, error in ((b"", RuntimeError), (b'other {"status":"OK"}\n', AssertionError)):
            with mock.patch.object(hardening.select, "select", return_value=([1], [], [])), \
                    mock.patch.object(os, "read", return_value=chunk), self.assertRaises(error):
                hardening.exchange(mock.Mock(), "expected", "fixture")

    def test_only_transient_reads_retry_inside_the_original_deadline(self):
        transient = subprocess.CompletedProcess([], 1, "", "Unable to connect to the server: i/o timeout")
        forbidden = subprocess.CompletedProcess([], 1, "", "Forbidden")
        success = subprocess.CompletedProcess([], 0, "{}", "")
        with mock.patch.object(subprocess, "run", side_effect=[transient, success]) as run:
            self.assertEqual(self.cluster.raw("get", "namespace", self.namespace, timeout=5), "{}")
            self.assertEqual(run.call_count, 2)
            self.assertLess(run.call_args.kwargs["timeout"], 5)
        for verb, result in (("get", forbidden), ("create", transient), ("delete", transient), ("exec", transient)):
            with self.subTest(verb=verb), mock.patch.object(subprocess, "run", return_value=result) as run:
                with self.assertRaises(RuntimeError):
                    self.cluster.raw(verb, "fixture")
                self.assertEqual(run.call_count, 1)
        with mock.patch.object(subprocess, "run", return_value=transient) as run:
            with self.assertRaises(RuntimeError):
                self.cluster.raw("get", "namespace", self.namespace)
            self.assertEqual(run.call_count, 3)

    def test_upload_timeout_is_separate_and_bounded(self):
        args = ["--expected-server", self.options.expected_server,
                "--kubeconfig", str(self.options.kubeconfig), "--bundle", str(self.options.bundle),
                "--build-started-at", str(self.options.build_started_at), "--output", str(self.options.output)]
        self.assertEqual(hardening.parse_args(args).upload_timeout, 600)
        self.assertEqual(hardening.parse_args(args).upload_workers, 1)
        for extra in (["--upload-workers", "9"], ["--upload-workers", "0"],
                      ["--upload-workers", "2", "--runtime-image", "registry.example.org/dubbo/test@sha256:" + "a" * 64]):
            with self.subTest(extra=extra), mock.patch("sys.stderr"), self.assertRaises(SystemExit):
                hardening.parse_args(args + extra)
        for seconds in (180, 900):
            options = hardening.parse_args(args + ["--upload-timeout", str(seconds)])
            self.assertEqual(options.upload_timeout, seconds)
            self.assertEqual(options.timeout, 180)
        for seconds in (0, 179, 901):
            with self.subTest(seconds=seconds), mock.patch("sys.stderr"), self.assertRaises(SystemExit):
                hardening.parse_args(args + ["--upload-timeout", str(seconds)])

    def test_parallel_parts_preserve_bytes_order_deadline_and_identity_checks(self):
        self.cluster.upload_workers = 3
        args = next(a for a in self.pod_target_commands() if a[0] == "cp")
        archive = pathlib.Path(args[1])
        archive.write_bytes(bytes(range(256)) + b"\x00\xff")
        parts = {}
        assembled = []

        def run(cmd, **kwargs):
            self.assertLessEqual(kwargs["timeout"], 30)
            self.assertEqual(cmd[:len(self.cluster.kube)], self.cluster.kube)
            self.assertIn("echo-client", cmd)
            if "-i" in cmd:
                self.assertRegex(cmd[-1], r"^/runtime/\.bundle-[0-9a-f]{32}-[0-2]$")
                parts[cmd[-1]] = kwargs["input"]
            else:
                self.assertIn("sha256sum -c", cmd[-6])
                self.assertEqual(cmd[-4], hardening.sha256(archive))
                assembled.append(b"".join(parts[name] for name in cmd[-3:]))
            return subprocess.CompletedProcess(cmd, 0, b"", b"")

        with mock.patch.object(self.cluster, "assert_owned"), mock.patch.object(self.cluster, "owned_resource") as before, \
                mock.patch.object(self.cluster, "postflight") as after, mock.patch.object(subprocess, "run", side_effect=run):
            self.cluster.run(self.cluster.kube, "-n", self.namespace, *args, timeout=30)
            self.assertEqual(assembled, [archive.read_bytes()])
            self.assertEqual(before.call_count, 5)
            self.assertEqual(after.call_count, 5)

    def test_parallel_transfer_aborts_before_assembly_on_failed_part_or_postflight(self):
        self.cluster.upload_workers = 2
        args = next(a for a in self.pod_target_commands() if a[0] == "cp")
        for changed in (True, False):
            def postflight(kind, name, verb, **kwargs):
                if changed and verb == "exec":
                    raise AssertionError("UID changed")
            with self.subTest(changed=changed), mock.patch.object(self.cluster, "assert_owned"), \
                    mock.patch.object(self.cluster, "owned_resource"), mock.patch.object(self.cluster, "postflight", side_effect=postflight), \
                    mock.patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 0 if changed else 1, b"", b"secret")) as run:
                with self.assertRaisesRegex(AssertionError if changed else RuntimeError, "UID changed|Runtime upload failed"):
                    self.cluster.run(self.cluster.kube, "-n", self.namespace, *args, timeout=30)
                self.assertTrue(all("-i" in call.args[0] for call in run.call_args_list))
                self.assertNotIn("secret", str(self.cluster.command_failure))

    def test_gate_applies_upload_budget_only_to_runtime_archive(self):
        bundle_args = next(args for args in self.pod_target_commands() if args[0] == "cp")
        commands = self.root / "native-xds-command-fixture"
        commands.mkdir()
        command_file = commands / ("a" * 32 + ".tmp")
        command_file.write_text("method=echo\nprotocol=tri\ncount=1\nmessage=fixture\nkey=fixture\ntimeout=3000\n")
        command_args = ["cp", str(command_file), "echo-client:/runtime/commands/" + command_file.name, "-c", "app"]
        self.cluster.resource_uids[("pod", "echo-client")] = "resource-uid"
        for args, limit in ((bundle_args, self.options.upload_timeout), (command_args, self.options.timeout + 20)):
            with self.subTest(runtime_archive=args == bundle_args), mock.patch.object(self.cluster, "assert_owned"), \
                    mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()), \
                    mock.patch.object(hardening.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, "", "")) as run:
                command = self.cluster.kube + ["-n", self.namespace] + args
                self.cluster.guarded_subprocess(command, timeout=9999)
                self.assertEqual(run.call_args.kwargs["timeout"], limit)
                self.cluster.guarded_subprocess(command, timeout=30)
                self.assertEqual(run.call_args.kwargs["timeout"], 30)

    def test_bundle_freshness_hashes_classpath_and_duplicate_versions(self):
        bundle = self.make_bundle()
        runtime = hardening.inventory(bundle, self.options.build_started_at)
        self.assertEqual(len(runtime["files"]), 2 + len(self.policy["reactor_required_artifacts"]) + len(self.policy["grpc_required_artifacts"]))
        self.assertEqual(runtime["build_jdk"], "17")
        destination = self.root / "staged"
        hardening.stage_bundle(bundle, destination, runtime)
        self.assertEqual(hardening.sha256(destination / self.jar), hardening.sha256(bundle / self.jar))
        self.assertEqual(runtime["sha256"], hardening.inventory(bundle, self.options.build_started_at)["sha256"])
        self.make_jar(bundle / "lib" / "dubbo-xds-3.3.6.jar", "dubbo-xds", version="3.3.6")
        with self.assertRaisesRegex(ValueError, "Duplicate artifact"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_stale_bundle_and_lib_symlinks_are_rejected(self):
        bundle = self.make_bundle()
        dependency = bundle / "lib" / ("dubbo-xds-" + self.revision + ".jar")
        os.utime(dependency, (1, 1))
        with self.assertRaisesRegex(ValueError, "Stale"):
            hardening.inventory(bundle, self.options.build_started_at)
        dependency.unlink()
        dependency.symlink_to(bundle / self.jar)
        with self.assertRaisesRegex(ValueError, "symlinks"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_inconsistent_manifest_classpath_is_rejected(self):
        bundle = self.make_bundle()
        self.make_jar(bundle / self.jar, "dubbo-xds-native-test-app", classpath=["lib/old.jar"])
        with self.assertRaisesRegex(ValueError, "classpath"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_bundle_mutation_during_staging_is_rejected(self):
        bundle = self.make_bundle()
        runtime = hardening.inventory(bundle, self.options.build_started_at)
        (bundle / self.jar).write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "changed during staging"):
            hardening.stage_bundle(bundle, self.root / "staged", runtime)

    def test_module_rebinding_and_partial_report_identity(self):
        self.init_reports()
        r = self.runner
        self.assertEqual(r.smoke.NAMESPACE, self.namespace)
        self.assertEqual(r.policy.NAMESPACE, self.namespace)
        self.assertIn(self.namespace, r.policy.HOST)
        self.assertIn(self.namespace, r.policy.CLUSTER)
        self.assertIn(self.namespace, r.policy.CDS)
        self.assertIn("/ns/" + self.namespace + "/", r.inflight.PRINCIPAL)
        self.assertIs(r.inflight.policy, r.policy)
        self.assertIs(r.traffic.policy, r.policy)
        self.assertIs(r.traffic.smoke, r.smoke)
        self.assertIs(r.policy.smoke, r.smoke)
        self.assertEqual(len(r.traffic.CASES), 14)
        output = r.smoke.pathlib.Path(r.directory / "partial.json")
        for status in ("running", "failed"):
            output.write_text(json.dumps({"status": status, "private_key": "do not record", "cases": []}))
            saved = json.loads(output.read_text())
            self.assertEqual(saved["runid"], r.runid)
            self.assertEqual(saved["runtime_sha256"], "runtime-fixture")
            self.assertEqual(saved["namespace"], self.namespace)
            self.assertNotIn("private_key", saved)

    def test_actual_smoke_main_runs_five_rpc_forms_and_linked_report(self):
        self.init_reports()
        r = self.runner
        diagnostics = {"connection": "READY", "resources": {"CDS": {"status": "ACKED"}}}

        def rpc(kube, method="echo", protocol="tri", count=1, **kwargs):
            if method == "inspect":
                return diagnostics
            return {"status": "OK", "values": ["v1:native-smoke"] * count * (3 if method == "stream" else 1)}

        with mock.patch.object(r.smoke, "rpc", side_effect=rpc) as call:
            result = r.child("smoke", r.smoke)
        self.assertEqual(result["case_count"], 5)
        self.assertEqual([(c.args[1], c.args[2]) for c in call.call_args_list[:5]],
                         [("echo", "tri"), ("async", "tri"), ("stream", "tri"), ("echo", "dubbo"), ("async", "dubbo")])
        saved = json.loads((r.directory / "smoke.json").read_text())
        self.assertEqual(saved["runtime_sha256"], "runtime-fixture")

    def test_actual_traffic_main_runs_all_fourteen_cases_offline(self):
        self.init_reports()
        r = self.runner
        manifest = hardening.render(self.namespace, self.owner)
        original = next(x for x in manifest["items"] if x["kind"] == "VirtualService")
        current, counters = copy.deepcopy(original), {}

        def apply(kube, value):
            nonlocal current
            self.assertEqual(value["metadata"]["namespace"], self.namespace)
            self.assertEqual(value["spec"]["hosts"], [r.policy.HOST])
            current = copy.deepcopy(value)

        def rpc(kube, method="echo", protocol="tri", count=1, message="native-smoke", key="native-smoke", timeout=3000):
            if method == "inspect":
                return {"connection": "READY", "resources": {"rds": {"status": "ACKED"}},
                        "accepted_routes": {"routes": [{"name": x.get("name", "baseline")} for x in current["spec"]["http"]]}}
            if message.startswith("stats:"):
                token = message.split(":", 1)[1]
                return {"status": "OK", "values": ["v1:" + json.dumps(counters.get(token, {"attempts": 0, "active": 0}))]}
            if message.startswith("reset:"):
                return {"status": "OK", "values": ["v1:reset"]}
            if not message.startswith("probe:"):
                return {"status": "OK", "values": ["v1:native-smoke"] * count}
            _, token, delay, failures = message.split(":")
            stats = {"active": 0, "attempts": 1, "cancelled": 0, "cancelled_while_running": 0,
                     "received_timeout_ms": [800], "previous_attempts": [""]}
            response = {"status": "OK", "values": ["v1:attempt=1"], "elapsed_ms": 30}
            if key == "native-deadline":
                stats.update(cancelled=1, cancelled_while_running=1, received_timeout_ms=[min(timeout, 180)])
                response.update(status="RPC_ERROR", values=[], errors={"DEADLINE_EXCEEDED": 1}, elapsed_ms=180)
            elif key == "native-retry" and method == "stream":
                response.update(status="RPC_ERROR", values=[], errors={"UNAVAILABLE": 1})
            elif key == "native-retry":
                stats.update(attempts=3, previous_attempts=["", "1", "2"], received_timeout_ms=[1000, 900, 800])
                response["values"] = ["v1:attempt=3"]
            elif key == "native-retry-budget":
                stats.update(attempts=2, received_timeout_ms=[350, 100])
                response.update(status="RPC_ERROR", values=[], errors={"DEADLINE_EXCEEDED": 1}, elapsed_ms=350)
            elif key == "native-fault-abort":
                stats.update(attempts=0, received_timeout_ms=[])
                response.update(status="RPC_ERROR", values=[], errors={"UNAVAILABLE": 1})
            elif key == "native-fault-delay":
                stats["received_timeout_ms"] = [550]
                response["elapsed_ms"] = 250
            elif key == "native-fault-deadline":
                stats.update(attempts=0, received_timeout_ms=[])
                response.update(status="RPC_ERROR", values=[], errors={"DEADLINE_EXCEEDED": 1}, elapsed_ms=120)
            counters[token] = stats
            return response

        with mock.patch.object(r.policy, "get_object", side_effect=lambda *args: copy.deepcopy(current)), \
                mock.patch.object(r.policy, "apply", side_effect=apply), mock.patch.object(r.smoke, "rpc", side_effect=rpc):
            result = r.child("traffic", r.traffic)
        self.assertEqual(result["status"], "passed")
        saved = json.loads((r.directory / "traffic.json").read_text())
        actual = {item["name"] for item in saved["cases"] if item["name"] in r.traffic.CASES}
        self.assertEqual(actual, set(r.traffic.CASES))
        self.assertTrue(all(item["result"]["verified"] for item in saved["cases"] if item["name"] in actual))
        self.assertEqual(saved["runtime_sha256"], "runtime-fixture")
        self.assertTrue(saved["restored"])
        backup = json.loads((r.directory / "traffic.baseline.json").read_text())
        self.assertEqual(backup["runid"], r.runid)
        self.assertEqual(current["spec"], original["spec"])

    def test_child_failure_and_stage_failure_keep_partial_identity_and_restore_argv(self):
        self.init_reports()
        r = self.runner
        old = sys.argv

        def main():
            path = r.policy.pathlib.Path(sys.argv[sys.argv.index("--output") + 1])
            path.write_text(json.dumps({"status": "running", "cases": [{"name": "started"}]}))
            raise RuntimeError("private_key must not be reported")

        with mock.patch.object(r.policy, "main", side_effect=main):
            with self.assertRaises(RuntimeError):
                r.stage("policy", lambda: r.child("policy", r.policy))
        self.assertIs(sys.argv, old)
        saved = json.loads((r.directory / "policy.json").read_text())
        self.assertEqual(saved["cases"], [{"name": "started"}])
        self.assertEqual(saved["status"], "failed")
        self.assertEqual(saved["runtime_sha256"], "runtime-fixture")
        root = json.loads(r.options.output.read_text())
        self.assertEqual(root["stages"][0]["status"], "failed")
        self.assertNotIn("private_key", json.dumps(root))

    def test_execute_failure_always_cleans_and_saves_partial_report(self):
        self.make_bundle()
        r = self.runner
        with mock.patch.object(r, "preflight", return_value={"read_only": True}), \
                mock.patch.object(r.cluster, "create_namespace", side_effect=lambda: setattr(r.cluster, "uid", "uid-1")), \
                mock.patch.object(r, "deploy", side_effect=RuntimeError("fixture startup failed")), \
                mock.patch.object(r.cluster, "cleanup", return_value={"verified": True, "namespace_absence_verified": True}) as cleanup, \
                mock.patch.object(hardening.subprocess, "run", side_effect=AssertionError("No subprocess allowed")):
            self.assertEqual(r.execute(), 1)
        cleanup.assert_called_once()
        report = json.loads(r.options.output.read_text())
        self.assertEqual(report["status"], "failed")
        self.assertTrue(report["cleanup"]["verified"])
        self.assertEqual(report["runid"], r.runid)
        self.assertEqual(report["runtime_sha256"], report["runtime"]["sha256"])
        self.assertEqual(report["stages"][-1]["name"], "deploy-current-bundle")
        self.assertEqual(report["stages"][-1]["status"], "failed")

    def test_execute_cleanup_failure_cannot_report_success(self):
        self.make_bundle()
        r = self.runner
        r.options.cases = ()
        with mock.patch.object(r, "preflight", return_value={}), mock.patch.object(r.cluster, "create_namespace", return_value=None), \
                mock.patch.object(r, "deploy", return_value={}), \
                mock.patch.object(r.cluster, "cleanup", side_effect=AssertionError("UID replaced")), \
                mock.patch.object(hardening.subprocess, "run", side_effect=AssertionError("No subprocess allowed")):
            self.assertEqual(r.execute(), 1)
        self.assertEqual(r.report["status"], "cleanup_failed")
        self.assertFalse(r.report["cleanup"]["verified"])

    def test_preflight_reads_only_server_and_istiod_version(self):
        with mock.patch.object(self.cluster, "raw", side_effect=[self.options.expected_server, "docker.io/istio/pilot:1.31.1"]) as raw:
            self.runner.preflight()
        self.assertIn("jsonpath={.clusters[0].cluster.server}", raw.call_args_list[0].args)
        self.assertNotIn("--raw", raw.call_args_list[0].args)
        self.assertEqual(raw.call_args_list[1].args[:5], ("-n", "istio-system", "get", "deployment", "istiod"))
        with mock.patch.object(self.cluster, "raw", return_value="https://other-cluster") as raw:
            with self.assertRaises(ValueError):
                self.runner.preflight()
        raw.assert_called_once()

    def test_pod_projection_never_requests_bootstrap_environment_or_annotations(self):
        command = self.cluster.kube + ["-n", self.namespace, "get", "pod", "echo-client", "-o", "json"]
        response = json.dumps({"metadata": self.resource_identity(), "spec": {"containers": []}})
        self.cluster.resource_uids[("pod", "echo-client")] = "resource-uid"
        with mock.patch.object(self.cluster, "assert_owned"), \
                mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()), \
                mock.patch.object(hardening.subprocess, "run",
                return_value=subprocess.CompletedProcess(command, 0, response, "")) as run:
            self.cluster.guarded_subprocess(command)
        actual = run.call_args.args[0]
        projection = actual[actual.index("-o") + 1]
        self.assertTrue(projection.startswith("go-template="))
        for excluded in (".env", ".annotations", ".volume", "bootstrap", "terminationMessage"):
            self.assertNotIn(excluded, projection)
        self.assertIn(".metadata.uid", projection)
        self.assertIn(".containerStatuses", projection)

    def test_enhanced_policy_weighted_least_request_mtls_deny_and_restore(self):
        self.init_reports()
        r = self.runner
        resources = {x["kind"].lower(): copy.deepcopy(x) for x in hardening.render(self.namespace, self.owner)["items"]
                     if x["kind"] in ("VirtualService", "DestinationRule")}
        original = copy.deepcopy(resources)
        denied = False

        def apply(kube, resource):
            nonlocal denied
            hardening.validate_resource(resource, self.namespace)
            if resource["kind"] == "AuthorizationPolicy":
                denied = True
            else:
                resources[resource["kind"].lower()] = copy.deepcopy(resource)

        def run(kube, *args, **kwargs):
            nonlocal denied
            if "get" in args and "authorizationpolicy" in args:
                return json.dumps({"metadata": {"labels": {hardening.OWNER: self.owner}}}) if denied else ""
            if "delete" in args:
                denied = False
            return ""

        def inspect():
            return {"connection": "READY", "resources": {"cds": {"status": "ACKED"}},
                    "accepted_routes": {"rds": [{"name": route.get("name", "baseline")} for route in resources["virtualservice"]["spec"]["http"]]},
                    "accepted_clusters": {r.policy.CLUSTER: {"lb_policy": "LEAST_REQUEST"}},
                    "accepted_endpoints": {r.policy.CLUSTER: {"endpoint_count": 2}}}

        def call(method="echo", protocol="tri", count=1, **kwargs):
            if method == "certificates":
                return {"connection": "READY", "certificates": {"agent": {"ready": True, "uri_sans": [r.inflight.PRINCIPAL]}},
                        "connections": [{"cluster": r.policy.CLUSTER, "connectivity": "READY", "tls": {
                            "ready": True, "alpn": "h2", "local_leaf_sha256": "local", "peer_leaf_sha256": "peer"}}]}
            if denied and protocol == "tri":
                return {"status": "RPC_ERROR", "errors": {"PERMISSION_DENIED": 1}, "values": []}
            if count == 800:
                return {"status": "OK", "values": ["v1:native-smoke"] * 760 + ["v2:native-smoke"] * 40}
            if count == 80:
                return {"status": "OK", "values": ["v1:native-smoke"] * 40 + ["v2:native-smoke"] * 40}
            return {"status": "OK", "values": ["v1:native-smoke"] * count * (3 if method == "stream" else 1)}

        with mock.patch.object(r.policy, "get_object", side_effect=lambda kube, kind, name: copy.deepcopy(resources[kind])), \
                mock.patch.object(r.policy, "apply", side_effect=apply), mock.patch.object(r.cluster, "run", side_effect=run), \
                mock.patch.object(r, "inspect", side_effect=inspect), mock.patch.object(r, "call", side_effect=call), \
                mock.patch.object(r, "churn", return_value={"overlapping_batches": 1}):
            self.assertEqual(r.enhanced_policy()["status"], "passed")
        saved = json.loads((r.directory / "policy-enhanced.json").read_text())
        names = {c["name"] for c in saved["cases"]}
        self.assertTrue({"95-5-subset", "least-request-executed", "mtls-public-diagnostics", "business-deny-echo",
                         "business-deny-async", "business-deny-stream", "binary-retained-during-business-deny",
                         "business-allow-restored-stream"}.issubset(names))
        self.assertTrue(saved["restored"])
        self.assertEqual(saved["runtime_sha256"], "runtime-fixture")
        self.assertFalse(denied)
        for kind in resources:
            self.assertEqual(resources[kind]["spec"], original[kind]["spec"])

    def test_churn_has_actual_concurrent_batches_and_joins_worker(self):
        self.init_reports()
        r = self.runner
        r.options.churn_updates = 4
        r.options.churn_interval = 0.05
        route = next(x for x in hardening.render(self.namespace, self.owner)["items"] if x["kind"] == "VirtualService")

        def call(method="echo", count=1, message="native-smoke", **kwargs):
            time.sleep(0.06)
            prefix = "v1:" if message == "hardening-churn" else "v2:"
            return {"status": "OK", "values": [prefix + message] * count}

        with mock.patch.object(r, "call", side_effect=call), \
                mock.patch.object(r.policy, "apply", side_effect=lambda *args: time.sleep(0.02)), \
                mock.patch.object(r, "wait_route", return_value={}):
            result = r.churn(route)
        self.assertEqual(result["updates"], 4)
        self.assertGreaterEqual(result["overlapping_batches"], 1)
        self.assertGreaterEqual(result["rpc_values"], 25)
        saved = json.loads((r.directory / "route-churn.json").read_text())
        self.assertEqual(saved["status"], "passed")
        self.assertEqual(saved["runtime_sha256"], "runtime-fixture")
        self.assertFalse(any(t.name == "native-hardening-load" for t in hardening.threading.enumerate()))

    def test_default_orchestration_selects_both_four_stream_inflight_batches(self):
        self.make_bundle()
        r = self.runner
        with mock.patch.object(r, "preflight", return_value={}), \
                mock.patch.object(r.cluster, "create_namespace", return_value=None), mock.patch.object(r, "deploy", return_value={}), \
                mock.patch.object(r, "child", return_value={"status": "passed"}) as child, \
                mock.patch.object(r, "enhanced_policy", return_value={"status": "passed"}), \
                mock.patch.object(r.cluster, "cleanup", return_value={"verified": True, "namespace_absence_verified": True}), \
                mock.patch.object(hardening.subprocess, "run", side_effect=AssertionError("No subprocess allowed")):
            self.assertEqual(r.execute(), 0)
        self.assertEqual([c.args[0] for c in child.call_args_list], ["smoke", "policy", "traffic", "inflight-withdrawal", "inflight-rbac"])
        for call in child.call_args_list[-2:]:
            self.assertIn("--all-streams", call.args[2])
            self.assertIn("--bundle", call.args[2])
        self.assertTrue(r.report["cleanup"]["verified"])

    def make_poms(self, revision="3.3.8-SNAPSHOT", grpc="1.81.0"):
        root = self.root / "source"
        documents = {
            "pom.xml": '<groupId>org.apache.dubbo</groupId><artifactId>dubbo-parent</artifactId>'
                '<version>${revision}</version><properties><revision>' + revision + '</revision>'
                '<grpc_version>9.99.0</grpc_version><grpc.version>8.88.0</grpc.version></properties>'
                '<dependencyManagement><dependencies><dependency><groupId>org.apache.dubbo</groupId>'
                '<artifactId>dubbo-dependencies-bom</artifactId><version>${project.version}</version>'
                '<type>pom</type><scope>import</scope></dependency></dependencies></dependencyManagement>',
            "dubbo-dependencies-bom/pom.xml": '<artifactId>dubbo-dependencies-bom</artifactId>'
                '<version>${revision}</version><properties><revision>' + revision + '</revision>'
                '<grpc.version>${grpc.family}</grpc.version><grpc.family>' + grpc + '</grpc.family></properties>'
                '<dependencyManagement><dependencies><dependency><groupId>io.grpc</groupId>'
                '<artifactId>grpc-core</artifactId><version>${grpc.version}</version>'
                '</dependency></dependencies></dependencyManagement>',
            "dubbo-test/xds/pom.xml": '<parent><version>${revision}</version></parent>'
                '<artifactId>dubbo-xds-native-test-app</artifactId>',
            "dubbo-xds/pom.xml": '<parent><version>${revision}</version></parent><artifactId>dubbo-xds</artifactId>'
                '<dependencies><dependency><groupId>io.grpc</groupId><artifactId>grpc-core</artifactId>'
                '</dependency></dependencies>',
        }
        for relative, content in documents.items():
            path = root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0">' + content + '</project>')
        return root

    def test_pom_policy_uses_current_revision_and_runtime_bom_not_generator_or_parent_property(self):
        root = self.make_poms()
        policy = hardening.version_policy(root)
        self.assertEqual(policy["dubbo"], "3.3.8-SNAPSHOT")
        self.assertEqual(policy["grpc"], "1.81.0")
        self.assertEqual(policy["grpc_required_artifacts"], ["grpc-core"])
        self.assertEqual(policy["grpc_managed_artifacts"], {"grpc-core": "1.81.0"})
        for source in policy["pom_sources"]:
            self.assertEqual(source["sha256"], hardening.sha256(root / source["file"]))

    def test_pom_revision_and_bom_changes_select_new_unique_artifact_without_fixed_versions(self):
        root = self.make_poms("3.4.2-SNAPSHOT", "1.90.0")
        with mock.patch.object(hardening, "ROOT", root):
            self.policy = hardening.version_policy()
            self.revision, self.grpc = self.policy["dubbo"], self.policy["grpc"]
            self.jar = hardening.APPLICATION + "-" + self.revision + ".jar"
            runtime = hardening.inventory(self.make_bundle(), self.options.build_started_at)
        self.assertEqual(runtime["application_jar"], "dubbo-xds-native-test-app-3.4.2-SNAPSHOT.jar")
        self.assertEqual(runtime["version_policy"]["grpc"], "1.90.0")
        rendered = hardening.render(self.namespace, self.owner, runtime["application_jar"])
        self.assertIn("/runtime/" + self.jar, json.dumps(rendered))
        self.assertNotIn("3.3.7-SNAPSHOT.jar", json.dumps(rendered))

    def test_pom_policy_honors_explicit_parent_dependency_management_override(self):
        root = self.make_poms()
        path = root / "pom.xml"
        path.write_text(path.read_text().replace('</dependencies></dependencyManagement>',
            '<dependency><groupId>io.grpc</groupId><artifactId>grpc-core</artifactId><version>1.82.0</version>'
            '</dependency></dependencies></dependencyManagement>'))
        self.assertEqual(hardening.version_policy(root)["grpc"], "1.82.0")

    def test_pom_policy_rejects_bom_revision_mismatch_and_unresolved_versions(self):
        root = self.make_poms()
        path = root / "dubbo-dependencies-bom/pom.xml"
        original = path.read_text()
        for changed, message in ((original.replace("3.3.8-SNAPSHOT", "3.3.7-SNAPSHOT"), "BOM does not match"),
                                 (original.replace("${grpc.family}", "${absent}"), "Unresolved/cyclic")):
            path.write_text(changed)
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                hardening.version_policy(root)

    def test_pom_policy_rejects_mixed_managed_grpc_and_direct_override(self):
        root = self.make_poms()
        path = root / "dubbo-dependencies-bom/pom.xml"
        original = path.read_text()
        path.write_text(original.replace('</dependencies></dependencyManagement>',
            '<dependency><groupId>io.grpc</groupId><artifactId>grpc-api</artifactId><version>1.78.0</version>'
            '</dependency></dependencies></dependencyManagement>'))
        with self.assertRaisesRegex(ValueError, "one consistent gRPC"):
            hardening.version_policy(root)
        path.write_text(original)
        path = root / "dubbo-xds/pom.xml"
        path.write_text(path.read_text().replace('</artifactId></dependency>',
                                                '</artifactId><version>1.78.0</version></dependency>'))
        with self.assertRaisesRegex(ValueError, "differs from the effective BOM"):
            hardening.version_policy(root)

    def test_uniform_old_app_and_dubbo_bundle_is_rejected_even_with_fresh_mtime(self):
        bundle = self.make_bundle()
        (bundle / self.jar).unlink()
        dependency = bundle / "lib" / ("dubbo-xds-" + self.revision + ".jar")
        dependency.unlink()
        old = "3.3.7-SNAPSHOT"
        dependency = bundle / "lib" / ("dubbo-xds-" + old + ".jar")
        self.make_jar(dependency, "dubbo-xds", old)
        self.make_jar(bundle / (hardening.APPLICATION + "-" + old + ".jar"), hardening.APPLICATION, old,
                      classpath=["lib/" + dependency.name])
        with self.assertRaisesRegex(ValueError, "current root revision"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_multiple_current_and_old_application_jars_are_rejected(self):
        bundle = self.make_bundle()
        self.make_jar(bundle / (hardening.APPLICATION + "-3.3.7-SNAPSHOT.jar"), hardening.APPLICATION, "3.3.7-SNAPSHOT")
        with self.assertRaisesRegex(ValueError, "unique application artifact"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_current_application_with_mixed_dubbo_versions_is_rejected(self):
        bundle = self.make_bundle()
        (bundle / "lib" / ("dubbo-common-" + self.revision + ".jar")).unlink()
        self.make_jar(bundle / "lib/dubbo-common-3.3.7-SNAPSHOT.jar", "dubbo-common", "3.3.7-SNAPSHOT")
        self.refresh_manifest(bundle)
        with self.assertRaisesRegex(ValueError, "Dubbo dependencies must match current root"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_all_grpc_components_including_unlisted_transitives_match_bom(self):
        bundle = self.make_bundle()
        for name in ("grpc-api", "grpc-util", "grpc-protobuf-lite"):
            self.make_jar(bundle / "lib" / (name + "-" + self.grpc + ".jar"), name, self.grpc, "io.grpc")
        self.refresh_manifest(bundle)
        runtime = hardening.inventory(bundle, self.options.build_started_at)
        self.assertEqual(runtime["version_policy"], self.policy)
        self.assertTrue(all(record["version"] == self.grpc for record in runtime["files"] if record["group"] == "io.grpc"))
        # Third-party artifacts need not be rebuilt to the reactor timestamp.
        for record in runtime["files"]:
            if record["group"] == "io.grpc":
                os.utime(bundle / record["file"], (1, 1))
        self.assertEqual(runtime["sha256"], hardening.inventory(bundle, self.options.build_started_at)["sha256"])

    def test_mixed_grpc_transitive_version_is_rejected(self):
        bundle = self.make_bundle()
        self.make_jar(bundle / "lib/grpc-api-1.78.0.jar", "grpc-api", "1.78.0", "io.grpc")
        self.refresh_manifest(bundle)
        with self.assertRaisesRegex(ValueError, "gRPC dependencies must match effective BOM"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_uniform_old_grpc_bundle_is_rejected_against_current_runtime_bom(self):
        bundle = self.make_bundle()
        for name in self.policy["grpc_required_artifacts"]:
            (bundle / "lib" / (name + "-" + self.grpc + ".jar")).unlink()
            self.make_jar(bundle / "lib" / (name + "-1.78.0.jar"), name, "1.78.0", "io.grpc")
        self.refresh_manifest(bundle)
        with self.assertRaisesRegex(ValueError, "gRPC dependencies must match effective BOM"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_filename_only_grpc_jars_are_version_checked_and_mixed_versions_rejected(self):
        bundle = self.make_bundle()
        path = bundle / "lib" / ("grpc-util-" + self.grpc + ".jar")
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr("fixture.class", b"no-maven-properties")
        self.refresh_manifest(bundle)
        runtime = hardening.inventory(bundle, self.options.build_started_at)
        record = next(record for record in runtime["files"] if record["artifact"] == "grpc-util")
        self.assertEqual(record["identity_source"], "filename")
        path.rename(bundle / "lib/grpc-util-1.78.0.jar")
        self.refresh_manifest(bundle)
        with self.assertRaisesRegex(ValueError, "gRPC dependencies must match effective BOM"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_grpc_duplicate_versions_and_missing_pom_declared_dependencies_are_rejected(self):
        bundle = self.make_bundle()
        name = self.policy["grpc_required_artifacts"][0]
        extra = bundle / "lib" / (name + "-1.78.0.jar")
        self.make_jar(extra, name, "1.78.0", "io.grpc")
        with self.assertRaisesRegex(ValueError, "Duplicate artifact"):
            hardening.inventory(bundle, self.options.build_started_at)
        extra.unlink()
        (bundle / "lib" / (name + "-" + self.grpc + ".jar")).unlink()
        self.refresh_manifest(bundle)
        with self.assertRaisesRegex(ValueError, "missing gRPC runtime dependencies"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_renamed_grpc_and_dubbo_maven_provenance_mismatch_is_rejected(self):
        for name, version, group in (("grpc-api", self.grpc, "io.grpc"), ("dubbo-common", self.revision, "org.apache.dubbo")):
            path = self.root / (name + "-" + version + ".jar")
            self.make_jar(path, name, "0.0.1", group)
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "Filename/Maven version mismatch"):
                hardening.artifact(path)

    def test_stale_current_application_and_application_symlink_are_rejected(self):
        bundle = self.make_bundle()
        path = bundle / self.jar
        os.utime(path, (1, 1))
        with self.assertRaisesRegex(ValueError, "Stale application"):
            hardening.inventory(bundle, self.options.build_started_at)
        target = self.root / self.jar
        path.rename(target)
        path.symlink_to(target)
        with self.assertRaisesRegex(ValueError, "without symlinks"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_imported_inflight_main_resolves_actual_jar_and_sources_stay_unchanged(self):
        bundle = self.make_bundle()
        self.init_reports()
        sources = [HERE / ("native-" + name + ".py") for name in hardening.CASES]
        before = {path: hardening.sha256(path) for path in sources}
        for case in ("withdrawal", "rbac"):
            # Reach the first cluster operation in the real main, after its local
            # application jar guard. No old-name file/alias exists in this bundle.
            with mock.patch.object(self.runner.policy, "get_object", side_effect=RuntimeError("fixture reached baseline")) as get, \
                    mock.patch.object(hardening.subprocess, "run", side_effect=AssertionError("No subprocess allowed")):
                with self.assertRaisesRegex(RuntimeError, "fixture reached baseline"):
                    self.runner.child("inflight-" + case, self.runner.inflight,
                                      ["--bundle", str(bundle), "--case", case, "--all-streams"])
            get.assert_called_once()
        self.assertEqual({path: hardening.sha256(path) for path in sources}, before)
        self.assertEqual([path.name for path in bundle.glob(hardening.APPLICATION + "-*.jar")], [self.jar])
        self.assertIs(self.runner.inflight.smoke, self.runner.smoke)
        self.assertEqual(self.runner.smoke.resolve_jar(bundle), bundle / self.jar)

    def test_standalone_smoke_renders_current_artifact_before_applying(self):
        bundle = self.make_bundle()
        smoke = hardening.load("smoke")
        inventory = hardening.inventory(bundle, self.options.build_started_at)
        image = "registry.example.org/dubbo/test@sha256:" + "d" * 64
        manifests = []
        uploads = []

        def run(kube, *args, **kwargs):
            if args[0] == "apply":
                manifests.append(pathlib.Path(args[-1]).read_text())
            if "get" in args:
                return image + " fixture-id"
            if "sha256sum" in args:
                return "\n".join(item["sha256"] + "  /runtime/" + item["file"] for item in inventory["files"])
            if "cp" in args:
                uploads.append(args)
                with hardening.tarfile.open(args[args.index("cp") + 1]) as archive:
                    self.assertIn(self.jar, archive.getnames())
            return ""

        with mock.patch.object(smoke, "run", side_effect=run):
            smoke.deploy([], bundle, 30)
            measured = smoke.deploy([], bundle, 30, runtime_image=image)
        self.assertEqual(len(uploads), 3)
        self.assertEqual(manifests[1].count(image), 3)
        self.assertEqual(set(measured), set(smoke.PODS))
        self.assertTrue(all(item["measured_runtime_sha256"] == inventory["sha256"] for item in measured.values()))
        self.assertEqual(manifests[0].count("/runtime/" + self.jar), 3)
        self.assertNotIn("-*.jar", manifests[0])
        self.make_jar(bundle / (hardening.APPLICATION + "-1.0.jar"), hardening.APPLICATION, "1.0")
        with mock.patch.object(smoke, "run") as commands, self.assertRaisesRegex(ValueError, "unique application"):
            smoke.deploy([], bundle, 30, recreate=True)
        commands.assert_not_called()

    def test_image_context_contains_only_verified_runtime_files(self):
        bundle = self.make_bundle()
        (bundle / "unrelated.txt").write_text("excluded")
        destination = self.root / "context"
        result = hardening.runtime_bundle.image_context(bundle, destination, self.options.build_started_at)
        expected = hardening.inventory(bundle, self.options.build_started_at)
        self.assertEqual(result["runtime_sha256"], expected["sha256"])
        self.assertEqual({path.relative_to(destination).as_posix() for path in destination.rglob("*") if path.is_file()},
                         {"Dockerfile"} | {"bundle/" + item["file"] for item in expected["files"]})
        dockerfile = (destination / "Dockerfile").read_text()
        self.assertIn("COPY bundle/ /opt/dubbo-xds/", dockerfile)
        self.assertIn(expected["sha256"], dockerfile)
        self.assertIn("FROM eclipse-temurin@sha256:", dockerfile)
        with self.assertRaises(FileExistsError):
            hardening.runtime_bundle.image_context(bundle, destination, self.options.build_started_at)

    def test_image_mode_requires_digest_and_matching_pod_image_before_materializing(self):
        image = "registry.example.org/dubbo/test@sha256:" + "a" * 64
        for invalid in ("registry.example.org/dubbo/test:latest", image[:-1], image + ";echo", "https://" + image):
            with self.assertRaises(ValueError):
                hardening.runtime_bundle.pinned_image(invalid)
        pod = {"spec": {"containers": [{"name": "app", "image": image}]}, "status": {"containerStatuses": []}}
        with self.assertRaisesRegex(AssertionError, "identity"):
            hardening.runtime_bundle.check_image(pod, image)
        with self.assertRaisesRegex(AssertionError, "selected runtime image"):
            hardening.runtime_bundle.check_image(pod, image[:-1] + "b")
        with self.assertRaises(ValueError):
            self.cluster.validate_exec(["sh", "-c", hardening.runtime_bundle.IMAGE_COPY + " ; true"], None)

    def test_image_deploy_uses_digest_and_rechecks_every_file_before_start(self):
        r = self.runner
        r.options.runtime_image = "registry.example.org/dubbo/test@sha256:" + "b" * 64
        r.bundle = self.make_bundle()
        runtime = r.report["runtime"] = hardening.inventory(r.bundle, self.options.build_started_at)
        r.modules()
        commands, manifests = [], []

        def run(kube, *args, **kwargs):
            self.assertNotIn("cp", args)
            if "exec" not in args:
                return ""
            pod = args[args.index("exec") + 1]
            executable = list(args[args.index("--") + 1:])
            r.cluster.validate_exec(executable, None)
            commands.append((pod, executable[0]))
            if executable[0] == "sha256sum":
                return "\n".join(item["sha256"] + "  /runtime/" + item["file"] for item in runtime["files"])
            if executable[0] == "pilot-agent":
                return "1.31.1"
            return "java" if "java -version 2>&1" in executable else ""

        pod = {"metadata": {"uid": "fixture"}, "spec": {"containers": [
            {"name": "app", "image": r.options.runtime_image}, {"name": "istio-proxy", "image": "istio/proxyv2:1.31.1"}]},
            "status": {"phase": "Running", "containerStatuses": [
                {"name": "app", "imageID": "fixture-id", "state": {"running": {}}}]}}
        with mock.patch.object(r.cluster, "assert_owned"), mock.patch.object(r.cluster, "apply", side_effect=lambda k, v: manifests.append(v)), \
                mock.patch.object(r.cluster, "run", side_effect=run), mock.patch.object(r.policy, "get_object", return_value=pod):
            result = r.deploy()
            self.assertEqual(result["delivery"], "image")
            self.assertNotIn("uploaded_runtime_sha256", result)
            self.assertEqual(result["deployed_runtime_sha256"], runtime["sha256"])
        for item in (x for x in manifests[0]["items"] if x["kind"] == "Pod"):
            self.assertEqual(item["spec"]["containers"][0]["image"], r.options.runtime_image)
            name = item["metadata"]["name"]
            self.assertEqual([action for pod, action in commands if pod == name][:3], ["sh", "sha256sum", "touch"])
            self.assertEqual(r.report["pod_runtime_measurements"][name]["measured_runtime_sha256"], runtime["sha256"])

    def test_hash_read_retries_truncated_prefix_and_requires_all_files_in_one_read(self):
        runtime = self.runner.report["runtime"] = hardening.inventory(self.make_bundle(), self.options.build_started_at)
        complete = "".join(item["sha256"] + "  /runtime/" + item["file"] + "\n" for item in runtime["files"])
        with mock.patch.object(self.cluster, "run", side_effect=[complete[:237], complete]) as run:
            self.runner.verify_pod_bundle("echo-v1")
            self.assertEqual(run.call_count, 2)
            self.assertEqual(run.call_args_list[0], run.call_args_list[1])
            self.assertIn("sha256sum", run.call_args.args)
        self.assertEqual([row["status"] for row in self.runner.report["runtime_hash_reads"]["echo-v1"]],
                         ["incomplete", "verified"])
        for invalid in ("0" * 64 + complete[64:], complete + complete, complete[1:]):
            with mock.patch.object(self.cluster, "run", return_value=invalid) as run, self.assertRaises(AssertionError):
                self.runner.verify_pod_bundle("echo-client")
            self.assertEqual(run.call_count, 1)
        with mock.patch.object(self.cluster, "run", return_value=complete[:237]) as run, self.assertRaises(AssertionError):
            self.runner.verify_pod_bundle("echo-v2")
        self.assertEqual(run.call_count, 3)
        self.assertEqual(set(self.runner.report["pod_runtime_measurements"]), {"echo-v1"})

    def test_overlay_only_sends_verified_xds_and_rejects_a_changed_input(self):
        bundle = self.make_bundle()
        runtime = hardening.inventory(bundle, self.options.build_started_at)
        archive = self.root / "bundle.tgz"
        hardening.runtime_bundle.xds_overlay(bundle, runtime, archive)
        with hardening.tarfile.open(archive) as payload:
            self.assertEqual(payload.getnames(), ["lib/dubbo-xds-" + self.revision + ".jar"])
            (bundle / payload.getnames()[0]).write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "overlay"):
            hardening.runtime_bundle.xds_overlay(bundle, runtime, archive)

    def test_inflight_overlay_verifies_both_pods(self):
        self.options.runtime_image = "registry.example.org/dubbo/test@sha256:" + "d" * 64
        self.options.overlay_xds_jar = True
        self.replay_inflight_main_through_gate("withdrawal")

    def test_inflight_image_mode_skips_bundle_upload_and_checks_both_pods(self):
        self.options.runtime_image = "registry.example.org/dubbo/test@sha256:" + "c" * 64
        self.replay_inflight_main_through_gate("withdrawal")

    def test_deploy_uses_actual_jar_in_manifest_archive_and_pod_hash_verification(self):
        self.options.timeout = 300
        self.options.upload_timeout = 720
        bundle = self.make_bundle()
        self.runner.report["runtime"] = hardening.inventory(bundle, self.options.build_started_at)
        self.runner.bundle = bundle
        self.runner.modules()
        r = self.runner
        archives, manifests, upload_timeouts = [], [], []

        def run(kube, *args, **kwargs):
            if "cp" in args:
                upload_timeouts.append(kwargs["timeout"])
                with hardening.tarfile.open(args[args.index("cp") + 1]) as archive:
                    archives.append(archive.getnames())
            if "java -version 2>&1" in args:
                return "openjdk version 17"
            if "pilot-agent" in args:
                return "1.31.1"
            return ""

        pod = {"metadata": {"uid": "fixture"}, "spec": {"containers": [
            {"name": "app", "image": "fixture-jdk"}, {"name": "istio-proxy", "image": "istio/proxyv2:1.31.1"}]},
            "status": {"containerStatuses": []}}
        with mock.patch.object(r.cluster, "assert_owned"), mock.patch.object(r.cluster, "apply", side_effect=lambda kube, value: manifests.append(value)), \
                mock.patch.object(r.cluster, "run", side_effect=run), mock.patch.object(r, "verify_pod_bundle") as verify, \
                mock.patch.object(r.policy, "get_object", return_value=pod):
            result = r.deploy()
            self.assertTrue(result["pod_hashes_verified"])
            self.assertEqual(result["uploaded_runtime_sha256"], result["deployed_runtime_sha256"])
        self.assertEqual(len(archives), len(r.smoke.PODS))
        self.assertEqual(upload_timeouts, [720] * len(r.smoke.PODS))
        for names in archives:
            self.assertEqual(set(names), {self.jar, "lib"} | {x["file"] for x in r.report["runtime"]["files"]})
        for pod in (x for x in manifests[0]["items"] if x["kind"] == "Pod"):
            self.assertIn("/runtime/" + self.jar, " ".join(pod["spec"]["containers"][0]["command"]))
        self.assertEqual([call.args[0] for call in verify.call_args_list], list(r.smoke.PODS))

    def test_real_bom_hessian_is_external_old_and_version_checked(self):
        bundle = self.make_bundle()
        runtime = hardening.inventory(bundle, self.options.build_started_at)
        record = next(item for item in runtime["files"] if item["artifact"] == "hessian-lite")
        self.assertEqual((record["group"], record["version"], record["reactor"]), ("org.apache.dubbo", "4.0.5", False))
        self.assertLess(record["mtime"], self.options.build_started_at)
        self.assertNotIn("org.apache.dubbo:hessian-lite", self.policy["reactor_artifacts"])
        self.assertEqual(self.policy["external_managed_artifacts"]["org.apache.dubbo:hessian-lite"], "4.0.5")
        (bundle / record["file"]).unlink()
        self.make_jar(bundle / "lib/hessian-lite-4.0.4.jar", "hessian-lite", "4.0.4")
        self.refresh_manifest(bundle)
        with self.assertRaisesRegex(ValueError, "actual BOM"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_application_runtime_closure_requires_qos_config_api_and_dubbo_protocol(self):
        bundle = self.make_bundle()
        for name in ("dubbo-qos", "dubbo-config-api", "dubbo-rpc-dubbo", "dubbo-qos-api", "dubbo-rpc-api"):
            with self.subTest(name=name):
                path = bundle / "lib" / (name + "-" + self.revision + ".jar")
                path.unlink()
                self.refresh_manifest(bundle)
                with self.assertRaisesRegex(ValueError, "runtime closure"):
                    hardening.inventory(bundle, self.options.build_started_at)
                self.make_jar(path, name)
        self.refresh_manifest(bundle)
        self.assertEqual(hardening.inventory(bundle, self.options.build_started_at)["version_policy"]["dubbo"], self.revision)

    def test_external_dubbo_group_unknown_identity_is_rejected(self):
        bundle = self.make_bundle()
        self.make_jar(bundle / "lib/unmanaged-1.0.jar", "unmanaged", "1.0")
        self.refresh_manifest(bundle)
        with self.assertRaisesRegex(ValueError, "actual BOM"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_each_child_verb_rejects_extra_resources_flags_and_namespace_paths(self):
        n = self.namespace
        bad = [
            ["get", "pod", "echo-client", "namespace", "historical-ns", "-o", "json"],
            ["get", "pod", "echo-client", "-o", "json", "--field-selector=anything"],
            ["get", "pod", "echo-client", "-o", "jsonpath={.spec.containers[*].env}"],
            ["delete", "pod", "echo-client", "namespace", "historical-ns"],
            ["delete", "pod", "echo-client", "echo-v1"], ["delete", "pod,namespace", "echo-client"],
            ["delete", "pod", "echo-client", "--all"], ["delete", "namespace", n],
            ["wait", "--for=condition=Ready", "pod/echo-client", "--timeout=0s"],
            ["wait", "--for=condition=Ready", "pod/echo-client", "--timeout=180s", "namespace/x"],
            ["cp", "/tmp/bundle.tgz", "historical-ns/echo-client:/runtime/bundle.tgz", "-c", "app"],
            ["cp", "historical-ns/echo-client:/runtime/bundle.tgz", "/tmp/bundle.tgz", "-c", "app"],
            ["cp", "/tmp/bundle.tgz", "echo-client:/var/run/secrets/kubernetes.io/serviceaccount/token", "-c", "app"],
            ["cp", "/tmp/bundle.tgz", "echo-client:/runtime/bundle.tgz", "-c", "app", "--namespace=" + n],
        ]
        with mock.patch.object(self.cluster, "assert_owned") as owned, mock.patch.object(hardening.subprocess, "run") as run:
            for args in bad:
                with self.subTest(args=args), self.assertRaises(ValueError):
                    self.cluster.guarded_subprocess(self.cluster.kube + ["-n", n] + args)
        run.assert_not_called()
        owned.assert_not_called()

    def test_exec_allowlist_blocks_tokens_bootstrap_certificates_env_and_arbitrary_java(self):
        bad = [["cat", "/var/run/secrets/kubernetes.io/serviceaccount/token"],
               ["cat", "/runtime/root.pem"], ["cat", "/runtime/rotation-observation.json"],
               ["env"], ["printenv"], ["java", "-jar", "/runtime/evil.jar"],
               ["sha256sum", "/runtime/bootstrap.json"], ["sh", "-c", "java -version 2>&1; env"],
               ["tar", "czf", "/runtime/dump.tgz", "/var/run/secrets"],
               ["touch", "/runtime/holds/../../bootstrap.json.release"],
               ["cat", "/runtime/commands/" + "a" * 32 + ".request"]]
        with mock.patch.object(hardening.subprocess, "run") as run:
            for executable in bad:
                with self.subTest(executable=executable), self.assertRaises(ValueError):
                    self.cluster.run(self.cluster.kube, "-n", self.namespace, "exec", "echo-client", "-c", "app", "--", *executable)
        run.assert_not_called()

    def test_patch_only_allows_exact_inflight_uid_selector_operations(self):
        name = "native-inflight-" + "a" * 12
        legitimate = [{"op": "test", "path": "/metadata/uid", "value": "uid-resource"},
                      {"op": "test", "path": "/spec/selector", "value": {"app": name}},
                      {"op": "replace", "path": "/spec/selector", "value": {"app": name + "-unselected"}}]
        command = self.cluster.kube + ["-n", self.namespace, "patch", "service", name, "--type=json", "-p"]
        with mock.patch.object(self.cluster, "assert_owned"), mock.patch.object(self.cluster, "owned_resource", return_value="uid-resource"), \
                mock.patch.object(hardening.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, "patched", "")) as run:
            self.cluster.guarded_subprocess(command + [json.dumps(legitimate)])
            self.assertEqual(run.call_count, 1)
            for path in ("/metadata/finalizers", "/metadata/labels", "/spec/selector/evil", "/spec/containers/0/env"):
                value = copy.deepcopy(legitimate)
                value[2]["path"] = path
                with self.subTest(path=path), self.assertRaises(ValueError):
                    self.cluster.guarded_subprocess(command + [json.dumps(value)])
            value = copy.deepcopy(legitimate)
            value[0]["value"] = "replaced"
            with self.assertRaises(AssertionError):
                self.cluster.guarded_subprocess(command + [json.dumps(value)])
        self.assertEqual(run.call_count, 1)

    def test_subresource_delete_has_server_uid_precondition_not_name_delete(self):
        self.cluster.uid = "uid-1"
        self.cluster.resource_uids[("authorizationpolicy", "temporary")] = "resource-1"
        metadata = {"metadata": {"uid": "resource-1", "labels": {hardening.OWNER: self.owner}}}
        current = json.dumps(self.namespace_object())
        with mock.patch.object(self.cluster, "raw", side_effect=[current, current, json.dumps(metadata), current, "deleted", current]) as raw:
            self.cluster.run(self.cluster.kube, "-n", self.namespace, "delete", "authorizationpolicy", "temporary", "--ignore-not-found=true")
        delete = raw.call_args_list[-2]
        self.assertEqual(delete.args, ("delete", "--raw", "/apis/security.istio.io/v1/namespaces/" + self.namespace + "/authorizationpolicies/temporary", "-f", "-"))
        self.assertEqual(json.loads(delete.kwargs["input"])["preconditions"], {"uid": "resource-1"})
        self.assertTrue(all(call.args[:3] != ("-n", self.namespace, "delete") for call in raw.call_args_list))

    def test_subresource_deletion_rejects_owner_uid_and_namespace_replacement(self):
        self.cluster.uid = "uid-1"
        for metadata in ({"uid": "resource-1", "labels": {hardening.OWNER: "other"}},
                         {"uid": "replacement", "labels": {hardening.OWNER: self.owner}}):
            self.cluster.resource_uids[("pod", "owned")] = "resource-1"
            with mock.patch.object(self.cluster, "assert_owned"), mock.patch.object(self.cluster, "resource_metadata", return_value=metadata), \
                    mock.patch.object(self.cluster, "raw") as raw:
                with self.assertRaises(AssertionError):
                    self.cluster.delete_resource("pod", "owned")
                raw.assert_not_called()
        with mock.patch.object(self.cluster, "current_namespace", return_value=self.namespace_object(uid="replaced")), \
                mock.patch.object(self.cluster, "raw") as raw:
            with self.assertRaises(AssertionError):
                self.cluster.delete_resource("pod", "owned")
            raw.assert_not_called()

    def test_cleanup_observes_late_ambiguous_create_without_adopting_or_deleting(self):
        self.cluster.create_attempted = True
        self.cluster.create_state = "unknown"
        current = json.dumps(self.namespace_object())
        with mock.patch.object(self.cluster, "raw", side_effect=["", "", current]) as raw, \
                mock.patch.object(hardening.time, "sleep"):
            result = self.cluster.cleanup()
        self.assertFalse(result["verified"])
        self.assertEqual(result["action"], "create-unverified")
        self.assertIsNone(self.cluster.uid)
        self.assertFalse(any("delete" in call.args for call in raw.call_args_list))

    def test_cleanup_does_not_verify_first_empty_get_for_ambiguous_create(self):
        self.cluster.create_attempted = True
        with mock.patch.object(self.cluster, "raw", return_value="") as raw, mock.patch.object(hardening.time, "sleep"), \
                mock.patch.object(hardening.time, "monotonic", side_effect=[0, 0, 6, 12, 18, 24, 30]):
            result = self.cluster.cleanup()
        self.assertFalse(result["verified"])
        self.assertFalse(result["namespace_absence_verified"])
        self.assertEqual(result["action"], "create-unobserved")
        self.assertIn("may still commit", result["recovery"])
        self.assertEqual(result["absence_observations"], 6)
        self.assertEqual(raw.call_count, 6)

    def test_late_create_with_foreign_owner_is_never_deleted(self):
        self.cluster.create_attempted = True
        with mock.patch.object(self.cluster, "raw", side_effect=["", json.dumps(self.namespace_object(owner="foreign"))]) as raw, \
                mock.patch.object(hardening.time, "sleep"):
            with self.assertRaises(AssertionError):
                self.cluster.cleanup()
        self.assertFalse(any("delete" in call.args for call in raw.call_args_list))

    def test_cleanup_records_repeated_sigint_sigterm_inside_delete_and_wait(self):
        self.cluster.create_attempted = True
        self.cluster.uid = "uid-1"
        previous = {sig: hardening.signal.getsignal(sig) for sig in (hardening.signal.SIGINT, hardening.signal.SIGTERM)}
        observations = 0

        def raw(*args, **kwargs):
            nonlocal observations
            if "delete" in args:
                hardening.signal.raise_signal(hardening.signal.SIGINT)
                hardening.signal.raise_signal(hardening.signal.SIGTERM)
                return "deleted"
            observations += 1
            if observations == 3:
                hardening.signal.raise_signal(hardening.signal.SIGTERM)
                hardening.signal.raise_signal(hardening.signal.SIGINT)
                return json.dumps(self.namespace_object())
            return "" if observations > 3 else json.dumps(self.namespace_object())

        with mock.patch.object(self.cluster, "raw", side_effect=raw), mock.patch.object(hardening.time, "sleep"):
            self.assertTrue(self.cluster.cleanup()["verified"])
        self.assertEqual(self.cluster.termination_requests, [hardening.signal.SIGINT, hardening.signal.SIGTERM,
                                                           hardening.signal.SIGTERM, hardening.signal.SIGINT])
        self.assertEqual({sig: hardening.signal.getsignal(sig) for sig in previous}, previous)

    def test_cleanup_signal_handlers_restore_on_failure(self):
        self.cluster.create_attempted = True
        previous = {sig: hardening.signal.getsignal(sig) for sig in (hardening.signal.SIGINT, hardening.signal.SIGTERM)}
        with mock.patch.object(self.cluster, "current_namespace", side_effect=RuntimeError("offline")):
            with self.assertRaises(RuntimeError):
                self.cluster.cleanup()
        self.assertEqual({sig: hardening.signal.getsignal(sig) for sig in previous}, previous)

    def test_public_redacts_sensitive_fields_and_sensitive_values_recursively(self):
        value = {"status": "failed", "token": "opaque-value", "Authorization": "arbitrary-value",
                 "secret": "opaque-value", "credential": "opaque-value", "api_token": "opaque-value",
                 "nested": [{"accessToken": "opaque-value", "safe": "Authorization: custom-value"}],
                 "values": ["Bearer abc", "-----BEGIN CERTIFICATE-----", "safe-rpc"], "count": 1}
        result = hardening.public(value)
        text = json.dumps(result)
        for forbidden in ("opaque-value", "arbitrary-value", "custom-value", "Bearer abc", "BEGIN CERTIFICATE"):
            self.assertNotIn(forbidden, text)
        self.assertEqual(result["values"][-1], "safe-rpc")
        self.assertEqual(result["count"], 1)

    def test_actual_smoke_rpc_publication_poll_and_cleanup_pass_precise_gate(self):
        self.init_reports()
        self.cluster.resource_uids[("pod", "echo-client")] = "resource-uid"
        commands = []

        def run(command, **kwargs):
            commands.append(command)
            return subprocess.CompletedProcess(command, 0, json.dumps({"status": "OK", "values": ["v1:native-smoke"]}) if "cat" in command else "", "")

        with mock.patch.object(self.cluster, "assert_owned"), \
                mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()), \
                mock.patch.object(hardening.subprocess, "run", side_effect=run):
            self.assertEqual(self.runner.smoke.rpc(self.cluster.kube)["status"], "OK")
        self.assertEqual([cmd[len(self.cluster.kube) + 2] for cmd in commands], ["cp", "exec", "exec", "exec"])

    def test_smoke_recovers_lost_ack_by_uuid_without_republishing(self):
        self.init_reports()
        self.cluster.resource_uids[("pod", "echo-client")] = "resource-uid"
        calls = []

        def run(command, **kwargs):
            if "cp" in command:
                return subprocess.CompletedProcess(command, 0, "", "")
            verb, path = command[command.index("--") + 1:][:2]
            calls.append((verb, path.rsplit(".", 1)[0]))
            if verb in ("mv", "rm") or len(calls) == 2:
                return subprocess.CompletedProcess(command, 1, "", "connection reset by peer")
            if len(calls) == 5:
                return subprocess.CompletedProcess(command, 1, "", "No such file or directory")
            return subprocess.CompletedProcess(command, 0, '{"status":"OK"}', "")

        with mock.patch.object(self.cluster, "assert_owned"), \
                mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()), \
                mock.patch.object(hardening.subprocess, "run", side_effect=run), mock.patch.object(time, "sleep"):
            self.assertEqual(self.runner.smoke.rpc(self.cluster.kube)["status"], "OK")
        self.assertEqual([verb for verb, path in calls], ["mv", "cat", "cat", "rm", "cat"])
        self.assertEqual(len({path for verb, path in calls}), 1)

    def test_smoke_fails_closed_on_unknown_publish_read_or_unconfirmed_removal(self):
        self.init_reports()
        self.cluster.resource_uids[("pod", "echo-client")] = "resource-uid"
        ok = subprocess.CompletedProcess([], 0, '{"status":"OK"}', "")
        denied = subprocess.CompletedProcess([], 1, "", "Forbidden")
        lost = subprocess.CompletedProcess([], 1, "", "unexpected EOF")
        for results in ([ok, denied], [ok, ok, denied], [ok, ok, ok, lost, ok], [ok, ok, ok, lost, denied]):
            with self.subTest(size=len(results)), mock.patch.object(self.cluster, "assert_owned"), \
                    mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()), \
                    mock.patch.object(hardening.subprocess, "run", side_effect=results) as run:
                with self.assertRaises(RuntimeError):
                    self.runner.smoke.rpc(self.cluster.kube)
                self.assertEqual(run.call_count, len(results))

    def test_inflight_uploaded_hashes_and_versions_are_measured_not_just_input(self):
        self.make_bundle()
        self.init_reports()
        module = self.runner.inflight
        inputs = hardening.inventory(self.options.bundle, self.options.build_started_at)
        output = "\n".join(item["sha256"] + "  /runtime/" + item["file"] for item in inputs["files"])
        with mock.patch.object(module.smoke, "run", side_effect=[output, "openjdk 17", "1.31.1"]) as run:
            result = module.measure_runtime(self.cluster.kube, "new-owned-pod", inputs)
        self.assertEqual(result["measured_runtime_sha256"], inputs["sha256"])
        self.assertEqual(len(result["files"]), len(inputs["files"]))
        self.assertTrue(all(item["version_evidence"].startswith("hash-matched-") for item in result["files"]))
        self.assertEqual(result["evidence_class"], "mock")
        self.assertFalse(result["live_verified"])
        self.assertIn("sha256sum", run.call_args_list[0].args)
        with mock.patch.object(module.smoke, "run", return_value=output.replace(inputs["files"][0]["sha256"], "0" * 64)):
            with self.assertRaisesRegex(AssertionError, "hash mismatch"):
                module.measure_runtime(self.cluster.kube, "new-owned-pod", inputs)

    def test_standalone_inflight_delete_uses_uid_precondition(self):
        module = hardening.load("inflight")
        with mock.patch.object(module.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, "", "")) as run:
            module.delete_with_uid(self.cluster.kube, "pod", "native-inflight-owned", "pod-uid")
        self.assertIn("--raw", run.call_args.args[0])
        self.assertEqual(json.loads(run.call_args.kwargs["input"])["preconditions"], {"uid": "pod-uid"})
        self.assertNotIn("-n", run.call_args.args[0])

    def test_mock_reports_cannot_be_mistaken_for_live_evidence(self):
        self.init_reports()
        path = self.runner.directory / "mock.json"
        self.runner.write(path, {"status": "passed", "evidence_class": "live", "live_verified": True})
        report = json.loads(path.read_text())
        self.assertEqual(report["evidence_class"], "mock")
        self.assertFalse(report["live_verified"])
        self.assertEqual(report["input_runtime_sha256"], "runtime-fixture")

    def test_churn_final_route_timeout_leaves_failed_leaf_report(self):
        self.init_reports()
        r = self.runner
        r.options.churn_updates = 2
        r.options.churn_interval = 0.05
        route = next(x for x in hardening.render(self.namespace, self.owner)["items"] if x["kind"] == "VirtualService")
        with mock.patch.object(r, "call", side_effect=lambda **kwargs: (time.sleep(0.04) or {"status": "OK", "values": ["v1:hardening-churn"] * 25})), \
                mock.patch.object(r.policy, "apply", side_effect=lambda *args: time.sleep(0.03)), \
                mock.patch.object(r, "wait_route", side_effect=TimeoutError("final route not accepted")):
            with self.assertRaises(TimeoutError):
                r.churn(route)
        report = json.loads((r.directory / "route-churn.json").read_text())
        self.assertEqual(report["status"], "failed")
        self.assertEqual(report["error_type"], "TimeoutError")
        self.assertFalse(any(t.name == "native-hardening-load" for t in hardening.threading.enumerate()))

    def replay_inflight_main_through_gate(self, case, interrupt_cleanup=False):
        self.options.upload_timeout = self.cluster.upload_timeout = 720
        bundle = self.make_bundle()
        self.runner.directory.mkdir()
        self.runner.report["runtime"] = hardening.inventory(bundle, self.options.build_started_at)
        self.runner.modules()
        r, c = self.runner, self.cluster
        c.uid = "uid-1"
        objects, commands, requests, holds, deletions = {}, [], {}, {}, []
        runtime = r.report["runtime"]
        for item in hardening.render(self.namespace, self.owner)["items"]:
            value = copy.deepcopy(item)
            value["metadata"]["uid"] = "initial-" + value["metadata"]["name"]
            value["metadata"]["resourceVersion"] = "1"
            key = (item["kind"].lower(), item["metadata"]["name"])
            objects[key] = value
            # The real deploy captured these baseline objects from create responses.
            c.resource_uids[key] = value["metadata"]["uid"]

        def object_value(kind, name):
            value = copy.deepcopy(objects[(kind, name)])
            if kind == "pod":
                value["spec"] = {k: value["spec"][k] for k in ("serviceAccountName", "restartPolicy", "containers")}
                value["spec"]["containers"] = [{k: container[k] for k in ("name", "image", "resources")}
                                                  for container in value["spec"]["containers"]]
                value["spec"]["containers"].append({"name": "istio-proxy", "image": "istio/proxyv2:1.31.1", "resources": {}})
                value["status"] = {"containerStatuses": [{"name": name, "containerID": name + "-id", "imageID": "fixture-id", "restartCount": 0,
                                                          "ready": True, "state": {"running": {}}} for name in ("app", "istio-proxy")]}
                value["metadata"].pop("annotations", None)
            return value

        def raw(*args, **kwargs):
            if args[:2] == ("get", "namespace"):
                return json.dumps(self.namespace_object())
            if args[0] == "delete":
                if interrupt_cleanup and c.cleaning:
                    hardening.signal.raise_signal(hardening.signal.SIGINT)
                    hardening.signal.raise_signal(hardening.signal.SIGTERM)
                plural, name = args[2].rsplit("/", 2)[-2:]
                kind = next(kind for kind, (_, resource) in hardening.RESOURCE_PATHS.items() if resource == plural)
                key = (kind, name)
                expected = json.loads(kwargs["input"])["preconditions"]["uid"]
                self.assertEqual(objects[key]["metadata"]["uid"], expected)
                deletions.append((key, expected))
                del objects[key]
                return "deleted"
            verb = args[2]
            if verb == "get":
                value = objects.get((args[3], args[4]))
                return json.dumps({"metadata": value["metadata"]}) if value else ""
            if verb == "create":
                value = json.loads(kwargs["input"])
                self.assertNotEqual(value["kind"], "List")
                key = (value["kind"].lower(), value["metadata"]["name"])
                self.assertNotIn(key, objects)
                value["metadata"]["uid"] = "created-" + key[1]
                value["metadata"]["resourceVersion"] = "1"
                objects[key] = value
                return json.dumps({"metadata": value["metadata"]})
            raise AssertionError("Unexpected offline API operation")

        def held(token, provider=False):
            data = holds[token]
            kind = data["kind"]
            released = data.get("released", False)
            prefix = "inflight:hold:" + token
            if provider:
                return {"status": "RELEASED" if released else "ACTIVE", "kind": kind, "attempts": 1, "cancelled": False,
                        "request_messages": ["hold:" + token] + ([token + ":1"] if data.get("sent") else []),
                        "half_closed": bool(data.get("sent"))}
            values = []
            if released:
                values = ([prefix] if kind == "unary" else [prefix + ":collected=2"] if kind == "client-stream"
                          else [prefix + ":" + str(i) for i in range(2 if kind == "bidi" else 3)])
            elif kind in ("stream", "bidi"):
                values = [prefix + ":" + str(i) for i in range(2 if data.get("sent") and kind == "bidi" else 1)]
            return {"status": "OK" if released else "ACTIVE", "terminals": int(released), "values": values,
                    "half_closed": bool(data.get("sent")), "started_at_ms": 1000, "completed_at_ms": 2000, "completion_elapsed_ms": 1000}

        def rpc(props):
            method, token = props["method"], props["message"]
            host = props.get("service", "echo." + self.namespace + ".svc.cluster.local")
            service = host.split(".", 1)[0]
            cluster = "outbound|7070||" + host
            selected = objects.get(("service", service), {}).get("spec", {}).get("selector", {}).get("app")
            withdrawn = selected == service + "-unselected"
            denied = ("authorizationpolicy", service + "-deny") in objects and props["protocol"] == "tri"
            failure = "UNAVAILABLE" if withdrawn else "PERMISSION_DENIED" if denied else None
            if method == "inspect":
                return {"connection": "READY", "resources": {"CDS": {"status": "ACKED"}}, "runtime_count": 1,
                        "process_start_ms": 100, "accepted_clusters": {cluster: {"active_requests": sum(not x.get("released") for x in holds.values())}},
                        "accepted_endpoints": {cluster: {"endpoint_count": 0 if withdrawn else 1}},
                        "targets": {protocol + "://" + host + ":" + port: {"available_instances": 0 if withdrawn else 1}
                                    for protocol, port in (("tri", "7070"), ("dubbo", "7071"))}}
            if method == "hold-start":
                if failure:
                    requests[token] = {"status": failure, "terminals": 1, "values": []}
                    return requests[token]
                holds[token] = {"kind": props["key"]}
                return held(token)
            if method == "hold-status":
                return held(token) if token in holds else requests[token]
            if method == "hold-send":
                holds[token]["sent"] = True
                return held(token)
            if method == "hold-forget":
                holds.pop(token, None)
                requests.pop(token, None)
                return {"status": "FORGOTTEN"}
            if failure:
                return {"status": "RPC_ERROR", "errors": {failure: 1}, "values": []}
            return {"status": "OK", "values": ["inflight:native-inflight"] * int(props["count"]) * (3 if method == "stream" else 1)}

        def subprocess_run(command, **kwargs):
            commands.append(command)
            args = command[len(c.kube):]
            self.assertEqual(args[:2], ["-n", self.namespace])
            verb, tail = args[2], args[3:]
            output = ""
            if verb == "get":
                key = (tail[0], tail[1])
                if key in objects:
                    output = json.dumps(object_value(*key)) if tail[-1] != "name" else tail[0] + "/" + tail[1]
            elif verb == "cp" and "/runtime/commands/" in tail[1]:
                requests[tail[1].split(":", 1)[1]] = pathlib.Path(tail[0]).read_text()
            elif verb == "cp" and tail[1].endswith(":/runtime/bundle.tgz"):
                self.assertEqual(kwargs["timeout"], self.options.upload_timeout)
            elif verb == "patch":
                value = objects[(tail[0], tail[1])]
                operations = json.loads(tail[tail.index("-p") + 1])
                self.assertEqual(value["metadata"]["uid"], operations[0]["value"])
                if operations[1]["path"] == "/metadata/resourceVersion":
                    self.assertEqual(value["metadata"]["resourceVersion"], operations[1]["value"])
                    self.assertEqual(operations[2]["path"], "/spec")
                    value["spec"] = operations[2]["value"]
                else:
                    self.assertEqual(value["spec"]["selector"], operations[1]["value"])
                    value["spec"]["selector"] = operations[2]["value"]
                value["metadata"]["resourceVersion"] = str(int(value["metadata"]["resourceVersion"]) + 1)
            elif verb == "exec":
                executable = tail[tail.index("--") + 1:]
                if executable[0] == "sha256sum":
                    output = "\n".join(item["sha256"] + "  /runtime/" + item["file"] for item in runtime["files"])
                elif executable == ["sh", "-c", "java -version 2>&1"]:
                    output = "openjdk 17"
                elif executable == ["pilot-agent", "version"]:
                    output = "1.31.1"
                elif executable[:3] == ["sh", "-c", 'cat > "$1.tmp" && mv "$1.tmp" "$1.request"']:
                    props = dict(line.split("=", 1) for line in kwargs["input"].splitlines())
                    requests[executable[-1] + ".json"] = rpc(props)
                elif executable[:3] == ["sh", "-c", 'cat "$1"']:
                    output = json.dumps(requests[executable[-1]])
                elif executable[0] == "cat":
                    path = executable[1]
                    output = json.dumps(held(path.rsplit("/", 1)[1][:-5], provider=True) if "/holds/" in path else requests[path])
                elif executable[0] == "mv":
                    props = dict(line.split("=", 1) for line in requests[executable[1]].splitlines())
                    requests[executable[2][:-8] + ".json"] = rpc(props)
                elif executable[0] == "touch":
                    for path in executable[1:]:
                        if path.endswith(".release"):
                            holds[path.rsplit("/", 1)[1][:-8]]["released"] = True
            return subprocess.CompletedProcess(command, 0, output, "")

        def wait_for(label, probe, predicate, timeout):
            value = probe()
            if not predicate(value):
                raise AssertionError("Offline replay did not satisfy barrier: " + label)
            return value

        with mock.patch.object(c, "raw", side_effect=raw), mock.patch.object(hardening.subprocess, "run", side_effect=subprocess_run), \
                mock.patch.object(r.policy, "wait_for", side_effect=wait_for):
            result = r.child("inflight-" + case, r.inflight, ["--bundle", str(bundle), "--case", case, "--all-streams"])
        self.assertEqual(result["status"], "passed")
        report = json.loads((r.directory / ("inflight-" + case + ".json")).read_text())
        self.assertEqual(report["evidence_class"], "mock")
        self.assertFalse(report["live_verified"])
        self.assertEqual(len(report["pod_runtime_measurements"]), 2)
        if self.options.runtime_image:
            self.assertEqual(report["runtime_image"], self.options.runtime_image)
            self.assertEqual(len(report["runtime_image_ids"]), 2)
            self.assertEqual(sum(hardening.runtime_bundle.IMAGE_COPY in command for command in commands), 2)
            self.assertEqual(sum(arg.endswith(":/runtime/bundle.tgz") for command in commands for arg in command),
                             2 if self.options.overlay_xds_jar else 0)
        self.assertTrue(all(value["measured_runtime_sha256"] == runtime["sha256"] for value in report["pod_runtime_measurements"].values()))
        for kind in ("unary", "stream", "client-stream", "bidi"):
            self.assertTrue(any(item["name"].endswith("-" + kind) and item["name"].startswith("completed-after-") for item in report["cases"]))
        self.assertEqual(len(deletions), 8 if case == "rbac" else 7)
        self.assertFalse(any(key[1].startswith("native-inflight-") for key in objects))
        self.assertTrue(all(command[len(c.kube) + 2] != "delete" for command in commands))
        if interrupt_cleanup:
            self.assertEqual(len(c.termination_requests), 14)
        self.assertFalse(c.cleaning)

    def test_actual_inflight_withdrawal_four_forms_upload_and_cleanup_through_gate(self):
        self.replay_inflight_main_through_gate("withdrawal")

    def test_actual_inflight_rbac_four_forms_upload_and_cleanup_through_gate(self):
        self.replay_inflight_main_through_gate("rbac")

    def test_actual_child_finally_cleanup_defers_repeated_signals(self):
        previous = {sig: hardening.signal.getsignal(sig) for sig in (hardening.signal.SIGINT, hardening.signal.SIGTERM)}
        self.replay_inflight_main_through_gate("rbac", interrupt_cleanup=True)
        self.assertEqual({sig: hardening.signal.getsignal(sig) for sig in previous}, previous)

    def test_cleanup_subprocesses_are_isolated_from_terminal_signal_group(self):
        self.cluster.create_attempted = True
        self.cluster.uid = "uid-1"
        current = json.dumps(self.namespace_object())
        with mock.patch.object(hardening.subprocess, "run", side_effect=[subprocess.CompletedProcess([], 0, value, "")
                for value in (current, current, "deleted", "")]) as run:
            self.assertTrue(self.cluster.cleanup()["verified"])
        self.assertTrue(all(call.kwargs["start_new_session"] for call in run.call_args_list))
        self.assertFalse(self.cluster.cleaning)

    def test_main_cleanup_signal_is_recorded_without_aborting_cleanup_or_losing_handlers(self):
        self.make_bundle()
        r, c = self.runner, self.cluster
        r.options.cases = ()
        previous = {sig: hardening.signal.getsignal(sig) for sig in (hardening.signal.SIGINT, hardening.signal.SIGTERM)}
        deleted = False

        def create():
            c.uid, c.create_attempted = "uid-1", True

        def raw(*args, **kwargs):
            nonlocal deleted
            if "delete" in args:
                deleted = True
                hardening.signal.raise_signal(hardening.signal.SIGTERM)
                hardening.signal.raise_signal(hardening.signal.SIGINT)
                return "deleted"
            return "" if deleted else json.dumps(self.namespace_object())

        with mock.patch.object(hardening, "parse_args", return_value=r.options), mock.patch.object(hardening, "Runner", return_value=r), \
                mock.patch.object(r, "preflight", return_value={}), mock.patch.object(r, "deploy", return_value={}), \
                mock.patch.object(c, "create_namespace", side_effect=create), mock.patch.object(c, "raw", side_effect=raw):
            self.assertEqual(hardening.main([]), 1)
        saved = json.loads(r.options.output.read_text())
        self.assertTrue(saved["cleanup"]["verified"])
        self.assertEqual(saved["status"], "failed")
        self.assertEqual(saved["termination_requests"], [hardening.signal.SIGTERM, hardening.signal.SIGINT])
        self.assertEqual({sig: hardening.signal.getsignal(sig) for sig in previous}, previous)

    def test_hessian_missing_or_without_actual_maven_identity_is_rejected(self):
        bundle = self.make_bundle()
        path = bundle / "lib/hessian-lite-4.0.5.jar"
        path.unlink()
        self.refresh_manifest(bundle)
        with self.assertRaisesRegex(ValueError, "external runtime dependencies"):
            hardening.inventory(bundle, self.options.build_started_at)
        with zipfile.ZipFile(path, "w") as jar:
            jar.writestr("fixture.class", b"no-identity")
        self.refresh_manifest(bundle)
        with self.assertRaisesRegex(ValueError, "external runtime dependencies"):
            hardening.inventory(bundle, self.options.build_started_at)

    def test_churn_final_rpc_failure_also_leaves_failed_leaf(self):
        self.init_reports()
        r = self.runner
        r.options.churn_updates = 2
        r.options.churn_interval = 0.05
        route = next(x for x in hardening.render(self.namespace, self.owner)["items"] if x["kind"] == "VirtualService")
        with mock.patch.object(r, "call", side_effect=lambda **kwargs: (time.sleep(0.04) or {"status": "OK", "values": ["v1:hardening-churn"] * 25})), \
                mock.patch.object(r.policy, "apply", side_effect=lambda *args: time.sleep(0.03)), mock.patch.object(r, "wait_route", return_value={}), \
                mock.patch.object(r.policy, "wait_for", side_effect=AssertionError("final route executed by wrong provider")):
            with self.assertRaises(AssertionError):
                r.churn(route)
        self.assertEqual(json.loads((r.directory / "route-churn.json").read_text())["status"], "failed")

    def pod_target_commands(self):
        upload = self.root / "native-hardening-upload-fixture"
        upload.mkdir(exist_ok=True)
        bundle = upload / "bundle.tgz"
        bundle.write_bytes(b"offline-bundle")
        return [
            ["get", "pod", "echo-client", "-o", "json"],
            ["get", "pod", "echo-client", "-o", "name"],
            ["get", "pod", "echo-client", "--ignore-not-found=true", "-o", "json"],
            ["wait", "--for=condition=Ready", "pod/echo-client", "--timeout=180s"],
            ["wait", "--for=jsonpath={.status.phase}=Running", "pod/echo-client", "--timeout=180s"],
            ["cp", str(bundle), "echo-client:/runtime/bundle.tgz", "-c", "app"],
            ["cp", str(bundle), self.namespace + "/echo-client:/runtime/bundle.tgz", "-c", "app"],
            ["exec", "echo-client", "-c", "app", "--", "touch", "/runtime/bundle-ready"],
            ["exec", "echo-client", "-c", "istio-proxy", "--", "pilot-agent", "version"],
            ["delete", "pod", "echo-client"],
            ["delete", "pod", "echo-client", "--ignore-not-found=true"],
        ]

    def reject_pod_targets(self, metadata):
        for args in self.pod_target_commands():
            self.cluster.resource_uids[("pod", "echo-client")] = "resource-uid"
            with self.subTest(args=args), mock.patch.object(self.cluster, "assert_owned"), \
                    mock.patch.object(self.cluster, "resource_metadata", return_value=metadata) as identity, \
                    mock.patch.object(hardening.subprocess, "run") as process, \
                    mock.patch.object(self.cluster, "raw") as raw:
                with self.assertRaises(AssertionError):
                    self.cluster.guarded_subprocess(self.cluster.kube + ["-n", self.namespace] + args)
                identity.assert_called_once_with("pod", "echo-client")
                process.assert_not_called()
                raw.assert_not_called()

    def test_each_pod_verb_rejects_missing_owner_label(self):
        self.reject_pod_targets({"uid": "resource-uid", "labels": {}})

    def test_each_pod_verb_rejects_foreign_owner(self):
        self.reject_pod_targets(self.resource_identity(owner="foreign"))

    def test_each_pod_verb_rejects_same_owner_replacement_uid(self):
        self.reject_pod_targets(self.resource_identity(uid="replacement"))

    def test_missing_pod_is_rejected_except_explicit_ignore_get_and_delete(self):
        for args in self.pod_target_commands():
            with self.subTest(args=args), mock.patch.object(self.cluster, "assert_owned"), \
                    mock.patch.object(self.cluster, "resource_metadata", return_value=None), \
                    mock.patch.object(hardening.subprocess, "run") as process:
                if args[0] in ("get", "delete") and "--ignore-not-found=true" in args:
                    result = self.cluster.guarded_subprocess(self.cluster.kube + ["-n", self.namespace] + args)
                    self.assertEqual((result.returncode, result.stdout), (0, ""))
                else:
                    with self.assertRaises(AssertionError):
                        self.cluster.guarded_subprocess(self.cluster.kube + ["-n", self.namespace] + args)
                process.assert_not_called()

    def test_target_identity_read_requests_only_owner_uid_and_version(self):
        with mock.patch.object(self.cluster, "raw", return_value=json.dumps({"metadata": self.resource_identity()})) as raw:
            self.cluster.resource_metadata("pod", "echo-client")
        self.assertEqual(raw.call_args.args[:5], ("-n", self.namespace, "get", "pod", "echo-client"))
        template = raw.call_args.args[-1]
        self.assertIn(".metadata.uid", template)
        self.assertIn(".metadata.resourceVersion", template)
        for forbidden in (".spec", ".env", ".secrets", ".annotations", ".status"):
            self.assertNotIn(forbidden, template)

    def test_get_rejects_foreign_or_replaced_response_after_identity_check(self):
        self.cluster.resource_uids[("pod", "echo-client")] = "resource-uid"
        for metadata in (self.resource_identity(owner="foreign"), self.resource_identity(uid="replacement")):
            with self.subTest(metadata=metadata), mock.patch.object(self.cluster, "assert_owned"), \
                    mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()), \
                    mock.patch.object(hardening.subprocess, "run", return_value=subprocess.CompletedProcess(
                        [], 0, json.dumps({"metadata": metadata}), "")):
                with self.assertRaises(AssertionError):
                    self.cluster.run(self.cluster.kube, "-n", self.namespace, "get", "pod", "echo-client", "-o", "json")

    def test_get_each_allowed_kind_requires_target_ownership(self):
        for kind in hardening.RESOURCE_PATHS:
            with self.subTest(kind=kind), mock.patch.object(self.cluster, "assert_owned"), \
                    mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity(owner="foreign")), \
                    mock.patch.object(hardening.subprocess, "run") as process:
                with self.assertRaises(AssertionError):
                    self.cluster.run(self.cluster.kube, "-n", self.namespace, "get", kind, "echo", "-o", "json")
                process.assert_not_called()

    def service_resource(self, name="owned"):
        return {"apiVersion": "v1", "kind": "Service", "metadata": {"name": name, "namespace": self.namespace},
                "spec": {"selector": {"app": name}, "ports": [{"port": 7070}]}}

    def test_get_to_create_collision_preserves_foreign_service_without_fallback(self):
        foreign = self.service_resource()
        foreign["metadata"].update(self.resource_identity(uid="foreign-uid", owner="foreign"))
        before = copy.deepcopy(foreign)
        server = {}

        def create(*args, **kwargs):
            self.assertEqual(args[2], "create")
            server["owned"] = foreign  # Appears after the empty GET, before server create.
            raise RuntimeError("AlreadyExists")

        with mock.patch.object(self.cluster, "assert_owned"), \
                mock.patch.object(self.cluster, "resource_metadata", return_value=None), \
                mock.patch.object(self.cluster, "raw", side_effect=create) as raw, \
                mock.patch.object(hardening.subprocess, "run") as process:
            with self.assertRaises(RuntimeError):
                self.cluster.apply(self.cluster.kube, self.service_resource())
            raw.assert_called_once()
            process.assert_not_called()
        self.assertEqual(server["owned"], before)
        self.assertNotIn(("service", "owned"), self.cluster.resource_uids)

    def test_list_creates_individually_and_stops_at_collision_without_overwrite(self):
        values = [self.service_resource(name) for name in ("first", "collision", "untouched")]
        foreign = copy.deepcopy(values[1])
        foreign["metadata"].update(self.resource_identity(uid="foreign-uid", owner="foreign"))
        server = {"collision": foreign}
        before = copy.deepcopy(foreign)

        def identity(kind, name):
            value = server.get(name)
            # Simulate a stale absent observation for the competing resource.
            return None if name == "collision" or value is None else value["metadata"]

        def create(*args, **kwargs):
            self.assertEqual(args[2], "create")
            value = json.loads(kwargs["input"])
            self.assertNotEqual(value["kind"], "List")
            name = value["metadata"]["name"]
            if name in server:
                raise RuntimeError("AlreadyExists")
            value["metadata"].update(self.resource_identity(uid="created-" + name))
            server[name] = value
            return json.dumps({"metadata": value["metadata"]})

        with mock.patch.object(self.cluster, "assert_owned"), mock.patch.object(self.cluster, "resource_metadata", side_effect=identity), \
                mock.patch.object(self.cluster, "raw", side_effect=create) as raw, mock.patch.object(hardening.subprocess, "run") as process:
            with self.assertRaises(RuntimeError):
                self.cluster.apply(self.cluster.kube, {"apiVersion": "v1", "kind": "List", "items": values})
            self.assertEqual(raw.call_count, 2)
            process.assert_not_called()
        self.assertEqual(server["collision"], before)
        self.assertNotIn("untouched", server)
        self.assertEqual(self.cluster.resource_uids[("service", "first")], "created-first")

    def test_initial_create_captures_uid_and_rejects_replacement_before_next_operation(self):
        with mock.patch.object(self.cluster, "assert_owned"), \
                mock.patch.object(self.cluster, "resource_metadata", side_effect=[None, self.resource_identity(uid="replacement")]), \
                mock.patch.object(self.cluster, "raw", return_value=json.dumps({"metadata": self.resource_identity()})) as raw:
            with self.assertRaises(AssertionError):
                self.cluster.apply(self.cluster.kube, self.service_resource())
        self.assertEqual(self.cluster.resource_uids[("service", "owned")], "resource-uid")
        self.assertEqual(raw.call_count, 1)

    def test_create_without_owned_uid_response_fails_closed(self):
        for response in ("", json.dumps({"metadata": self.resource_identity(owner="foreign")}),
                         json.dumps({"metadata": {"labels": {hardening.OWNER: self.owner}}})):
            self.cluster.resource_creates.clear()
            with self.subTest(response=response), mock.patch.object(self.cluster, "assert_owned"), \
                    mock.patch.object(self.cluster, "resource_metadata", return_value=None), \
                    mock.patch.object(self.cluster, "raw", return_value=response) as raw, \
                    mock.patch.object(hardening.subprocess, "run") as process:
                with self.assertRaises(AssertionError):
                    self.cluster.apply(self.cluster.kube, self.service_resource())
                raw.assert_called_once()
                process.assert_not_called()

    def exercise_spec_update(self, race=None):
        self.cluster.resource_uids[("service", "owned")] = "resource-uid"
        value = self.service_resource()
        server = copy.deepcopy(value)
        server["metadata"].update(self.resource_identity())
        observed = copy.deepcopy(server["metadata"])
        server["spec"]["selector"] = {"app": "old"}
        concurrent = None

        def patch(command, **kwargs):
            nonlocal concurrent
            if race == "uid":
                server["metadata"]["uid"] = "replacement"
                server["metadata"]["labels"][hardening.OWNER] = "foreign"
            elif race == "rv":
                server["metadata"]["resourceVersion"] = "2"
                server["spec"]["selector"] = {"app": "concurrent-writer"}
            concurrent = copy.deepcopy(server)
            operations = json.loads(command[command.index("-p") + 1])
            self.assertEqual([(op["op"], op["path"]) for op in operations], [
                ("test", "/metadata/uid"), ("test", "/metadata/resourceVersion"), ("replace", "/spec")])
            self.assertEqual(operations[0]["value"], "resource-uid")
            self.assertEqual(operations[1]["value"], "1")
            self.assertEqual(command[-2:], ["-o", "name"])
            # Model the server's atomic JSONPatch tests: no replacements until all tests pass.
            for operation, field in zip(operations[:2], ("uid", "resourceVersion")):
                if server["metadata"][field] != operation["value"]:
                    return subprocess.CompletedProcess(command, 1, "private payload", "conflict")
            server["spec"] = operations[2]["value"]
            return subprocess.CompletedProcess(command, 0, "service/owned", "")

        with mock.patch.object(self.cluster, "assert_owned"), \
                mock.patch.object(self.cluster, "resource_metadata", return_value=observed), \
                mock.patch.object(self.cluster, "raw") as raw, \
                mock.patch.object(hardening.subprocess, "run", side_effect=patch) as process:
            if race:
                with self.assertRaises(RuntimeError):
                    self.cluster.apply(self.cluster.kube, value)
                self.assertEqual(server, concurrent)
            else:
                self.cluster.apply(self.cluster.kube, value)
                self.assertEqual(server["spec"], value["spec"])
            process.assert_called_once()
            raw.assert_not_called()

    def test_existing_owned_spec_uses_guarded_server_uid_and_resource_version_tests(self):
        self.exercise_spec_update()

    def test_existing_spec_uid_replacement_race_is_rejected_atomically(self):
        self.exercise_spec_update("uid")

    def test_existing_spec_resource_version_race_preserves_concurrent_writer(self):
        self.exercise_spec_update("rv")

    def test_existing_spec_foreign_replaced_or_missing_version_never_mutates(self):
        for identity in (self.resource_identity(owner="foreign"), self.resource_identity(uid="replacement"),
                         self.resource_identity(rv="")):
            self.cluster.resource_uids[("service", "owned")] = "resource-uid"
            with self.subTest(identity=identity), mock.patch.object(self.cluster, "assert_owned"), \
                    mock.patch.object(self.cluster, "resource_metadata", return_value=identity), \
                    mock.patch.object(self.cluster, "raw") as raw, mock.patch.object(hardening.subprocess, "run") as process:
                with self.assertRaises(AssertionError):
                    self.cluster.apply(self.cluster.kube, self.service_resource())
                raw.assert_not_called()
                process.assert_not_called()

    def test_spec_update_guard_rechecks_resource_version_before_sending(self):
        self.cluster.resource_uids[("service", "owned")] = "resource-uid"
        with mock.patch.object(self.cluster, "assert_owned"), \
                mock.patch.object(self.cluster, "resource_metadata", side_effect=[
                    self.resource_identity(), self.resource_identity(), self.resource_identity(rv="2")]), \
                mock.patch.object(self.cluster, "raw") as raw, mock.patch.object(hardening.subprocess, "run") as process:
            with self.assertRaises(AssertionError):
                self.cluster.apply(self.cluster.kube, self.service_resource())
            raw.assert_not_called()
            process.assert_not_called()

    def test_list_dry_validation_rejects_all_invalid_scopes_before_first_write(self):
        invalid = [self.service_resource("foreign"), {"kind": "Namespace", "metadata": {"name": self.namespace}},
                   {"apiVersion": "networking.istio.io/v1", "kind": "VirtualService",
                    "metadata": {"name": "exported", "namespace": self.namespace},
                    "spec": {"hosts": ["echo." + self.namespace + ".svc.cluster.local"], "exportTo": ["*"]}}]
        invalid[0]["metadata"]["namespace"] = "foreign"
        for value in invalid:
            with self.subTest(kind=value["kind"]), mock.patch.object(self.cluster, "raw") as raw, \
                    mock.patch.object(self.cluster, "resource_metadata") as identity, \
                    mock.patch.object(hardening.subprocess, "run") as process:
                with self.assertRaises(ValueError):
                    self.cluster.apply(self.cluster.kube, {"apiVersion": "v1", "kind": "List", "items": [
                        self.service_resource(), value]})
                raw.assert_not_called()
                identity.assert_not_called()
                process.assert_not_called()

    def test_internal_spec_update_cannot_open_arbitrary_child_patch(self):
        self.init_reports()
        self.cluster.resource_uids[("service", "owned")] = "resource-uid"
        value = self.service_resource()
        value["metadata"]["labels"] = {hardening.OWNER: self.owner}
        operations = self.cluster.spec_operations(value, self.resource_identity())
        prefix = self.cluster.kube + ["-n", self.namespace, "patch", "service", "owned", "--type=json", "-p"]
        with mock.patch.object(self.cluster, "assert_owned"), \
                mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()), \
                mock.patch.object(hardening.subprocess, "run") as process:
            with self.assertRaises(ValueError):
                self.cluster.guarded_subprocess(prefix + [json.dumps(operations)])
            for module in (self.runner.smoke, self.runner.inflight):
                with self.assertRaises(ValueError):
                    module.subprocess.run(prefix + [json.dumps(operations)], _update=value)
            for field in ("/metadata/labels", "/metadata/finalizers", "/spec/selector", "/spec/containers/0/env"):
                invalid = copy.deepcopy(operations)
                invalid[2]["path"] = field
                with self.subTest(field=field), self.assertRaises(AssertionError):
                    self.cluster.guarded_subprocess(prefix + [json.dumps(invalid)], _update=value)
            foreign = copy.deepcopy(value)
            foreign["metadata"]["namespace"] = "foreign"
            with self.assertRaises(ValueError):
                self.cluster.guarded_subprocess(prefix + [json.dumps(operations)], _update=foreign)
            changed = copy.deepcopy(value)
            changed["metadata"]["finalizers"] = ["unauthorized"]
            with self.assertRaises(ValueError):
                self.cluster.guarded_subprocess(prefix + [json.dumps(operations)], _update=changed)
            process.assert_not_called()

    def test_late_create_beyond_entire_window_still_cannot_recover_uid_from_get(self):
        self.cluster.create_attempted = True
        self.cluster.create_state = "unknown"
        clock = [0]
        observed = []
        deleted = [False]

        def current():
            observed.append(clock[0])
            return None if clock[0] < 35 or deleted[0] else self.namespace_object()

        def delete(*args, **kwargs):
            self.assertEqual(args[:2], ("delete", "--raw"))
            self.assertEqual(json.loads(kwargs["input"])["preconditions"], {"uid": "uid-1"})
            deleted[0] = True
            return "deleted"

        with mock.patch.object(self.cluster, "current_namespace", side_effect=current), \
                mock.patch.object(hardening.time, "monotonic", side_effect=lambda: clock[0]), \
                mock.patch.object(hardening.time, "sleep", side_effect=lambda _: clock.__setitem__(0, clock[0] + 10)), \
                mock.patch.object(self.cluster, "raw", side_effect=delete) as raw:
            result = self.cluster.cleanup()
            self.assertFalse(result["verified"])
            self.assertFalse(result["namespace_absence_verified"])
            self.assertIsNone(self.cluster.uid)
            self.assertEqual(observed, [0, 10, 20, 30])
            raw.assert_not_called()
            clock[0] = 40  # API commit is later than every prior observation.
            unresolved = self.cluster.cleanup()
            self.assertFalse(unresolved["verified"])
            self.assertFalse(unresolved["namespace_absence_verified"])
            self.assertIsNone(self.cluster.uid)
            self.assertIn("public owner label is not identity proof", unresolved["recovery"])
            raw.assert_not_called()

    def test_unknown_never_observed_create_saves_unverified_partial_and_nonzero_with_signals(self):
        self.make_bundle()
        self.runner.options.cases = ()
        clock = [0]
        previous = {sig: hardening.signal.getsignal(sig) for sig in (hardening.signal.SIGINT, hardening.signal.SIGTERM)}

        def raw(*args, **kwargs):
            if args[0] == "create":
                raise TimeoutError("unknown create response")
            self.assertEqual(args[:2], ("get", "namespace"))
            return ""

        def sleep(_):
            hardening.signal.raise_signal(hardening.signal.SIGINT)
            hardening.signal.raise_signal(hardening.signal.SIGTERM)
            clock[0] += 10

        with mock.patch.object(self.runner, "preflight", return_value={}), \
                mock.patch.object(self.cluster, "raw", side_effect=raw) as calls, \
                mock.patch.object(hardening.time, "monotonic", side_effect=lambda: clock[0]), \
                mock.patch.object(hardening.time, "sleep", side_effect=sleep):
            self.assertEqual(self.runner.execute(), 1)
        saved = json.loads(self.options.output.read_text())
        self.assertEqual(saved["status"], "cleanup_failed")
        self.assertEqual(saved["error_type"], "TimeoutError")
        self.assertFalse(saved["cleanup"]["verified"])
        self.assertFalse(saved["cleanup"]["namespace_absence_verified"])
        self.assertEqual(saved["cleanup"]["create_state"], "unknown")
        self.assertIn("may still commit", saved["cleanup"]["recovery"])
        self.assertEqual(saved["runid"], self.runner.runid)
        self.assertEqual(saved["runtime_sha256"], saved["runtime"]["sha256"])
        self.assertFalse(saved["live_verified"])
        self.assertEqual(len(saved["termination_requests"]), 6)
        self.assertFalse(any("delete" in call.args for call in calls.call_args_list))
        self.assertEqual({sig: hardening.signal.getsignal(sig) for sig in previous}, previous)

    def test_namespace_create_response_uid_rejects_copied_owner_replacement_and_cleanup(self):
        self.init_reports()
        created = self.namespace_object(uid="created-original")
        replacement = self.namespace_object(uid="copied-owner-replacement")
        with mock.patch.object(self.cluster, "raw", side_effect=[
                "", json.dumps(created), json.dumps(replacement), json.dumps(replacement)]) as raw:
            with self.assertRaisesRegex(AssertionError, "Postflight identity unverified"):
                self.runner.stage("namespace-create", self.cluster.create_namespace)
            with self.assertRaises(AssertionError):
                self.cluster.cleanup()
        self.assertEqual(self.cluster.uid, "created-original")
        self.assertEqual(self.cluster.namespace_identity["resourceVersion"], "1")
        self.assertFalse(any("delete" in call.args for call in raw.call_args_list))
        saved = json.loads(self.options.output.read_text())
        self.assertEqual(saved["namespace_create"]["identity"]["uid"], "created-original")
        self.assertEqual(saved["stages"][0]["status"], "failed")
        self.assertFalse(saved["cleanup"]["verified"])
        self.assertFalse(saved["live_verified"])

    def test_namespace_malformed_create_ack_never_uses_get_to_establish_identity(self):
        responses = ["", "namespace/name created", "null", "[]", "{}", '{"metadata":null}']
        for field in ("uid", "resourceVersion", "labels"):
            value = self.namespace_object()
            value["metadata"].pop(field)
            responses.append(json.dumps(value))
        wrong_type = self.namespace_object()
        wrong_type["metadata"]["uid"] = ["not-a-uid"]
        responses.append(json.dumps(wrong_type))
        responses.append(json.dumps(self.namespace_object(owner="foreign")))
        for response in responses:
            cluster = hardening.Kubectl(self.options, self.namespace, self.owner)
            with self.subTest(response=response), mock.patch.object(cluster, "raw", side_effect=[
                    "", response, json.dumps(self.namespace_object())]) as raw:
                with self.assertRaisesRegex(AssertionError, "Create response identity unverified"):
                    cluster.create_namespace()
                self.assertEqual(raw.call_count, 2)  # No post-create GET on a malformed ack.
                result = cluster.cleanup()
            self.assertIsNone(cluster.uid)
            self.assertEqual(cluster.create_state, "acknowledged-unverified")
            self.assertFalse(result["verified"])
            self.assertIn("public owner label is not identity proof", result["recovery"])
            self.assertFalse(any("delete" in call.args for call in raw.call_args_list))

    def test_namespace_unknown_create_with_later_matching_label_requires_manual_recovery(self):
        with mock.patch.object(self.cluster, "raw", side_effect=[
                "", subprocess.TimeoutExpired("synthetic-create", 1), json.dumps(self.namespace_object())]) as raw:
            with self.assertRaises(subprocess.TimeoutExpired):
                self.cluster.create_namespace()
            result = self.cluster.cleanup()
        self.assertEqual(self.cluster.create_state, "unknown")
        self.assertIsNone(self.cluster.uid)
        self.assertFalse(result["verified"])
        self.assertFalse(result["namespace_absence_verified"])
        self.assertFalse(any("delete" in call.args for call in raw.call_args_list))

    def test_unremembered_matching_label_targets_cannot_be_read_executed_or_deleted(self):
        for args in self.pod_target_commands():
            with self.subTest(args=args), mock.patch.object(self.cluster, "assert_owned"), \
                    mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()), \
                    mock.patch.object(self.cluster, "raw") as raw, mock.patch.object(hardening.subprocess, "run") as process:
                with self.assertRaisesRegex(AssertionError, "no captured create UID"):
                    self.cluster.run(self.cluster.kube, "-n", self.namespace, *args)
                self.assertFalse(self.cluster.resource_uids)
                raw.assert_not_called()
                process.assert_not_called()

    def test_apply_rejects_existing_matching_public_label_including_serviceaccount(self):
        for value in (self.service_resource(), {"apiVersion": "v1", "kind": "ServiceAccount",
                "metadata": {"name": "native-xds", "namespace": self.namespace}}):
            with self.subTest(kind=value["kind"]), mock.patch.object(self.cluster, "assert_owned"), \
                    mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()), \
                    mock.patch.object(self.cluster, "raw") as raw, mock.patch.object(hardening.subprocess, "run") as process:
                with self.assertRaisesRegex(AssertionError, "refusing adoption"):
                    self.cluster.apply(self.cluster.kube, value)
                raw.assert_not_called()
                process.assert_not_called()
                self.assertFalse(self.cluster.resource_uids)
                self.assertFalse(self.cluster.resource_creates)

    def test_list_public_label_collision_preserves_origin_and_blocks_cascading_cleanup(self):
        self.init_reports()
        self.cluster.uid = "uid-1"
        self.cluster.create_attempted = True
        values = [self.service_resource(name) for name in ("first", "collision", "untouched")]
        foreign = copy.deepcopy(values[1])
        foreign["metadata"].update(self.resource_identity(uid="foreign-copied-label"))
        server = {"collision": foreign}
        before = copy.deepcopy(foreign)

        def raw(*args, **kwargs):
            if args[:2] == ("get", "namespace"):
                return json.dumps(self.namespace_object())
            if args[2] == "get":
                value = server.get(args[4])
                return json.dumps({"metadata": value["metadata"]}) if value else ""
            self.assertEqual(args[2], "create")
            value = json.loads(kwargs["input"])
            self.assertEqual(value["metadata"]["name"], "first")
            value["metadata"].update(self.resource_identity(uid="first-create-response"))
            server["first"] = value
            return json.dumps({"metadata": value["metadata"]})

        with mock.patch.object(self.cluster, "raw", side_effect=raw) as calls, \
                mock.patch.object(hardening.subprocess, "run") as process:
            with self.assertRaisesRegex(AssertionError, "refusing adoption"):
                self.runner.stage("list-create", lambda: self.cluster.apply(
                    self.cluster.kube, {"apiVersion": "v1", "kind": "List", "items": values}))
            with self.assertRaisesRegex(AssertionError, "no captured create UID"):
                self.cluster.cleanup()
            process.assert_not_called()
        self.assertEqual(server["collision"], before)
        self.assertNotIn("untouched", server)
        self.assertEqual(self.cluster.resource_uids, {("service", "first"): "first-create-response"})
        self.assertFalse(any("delete" in call.args for call in calls.call_args_list))
        saved = json.loads(self.options.output.read_text())
        self.assertEqual(saved["resource_creates"][0]["uid"], "first-create-response")
        self.assertEqual(saved["resource_collisions"], [{"kind": "service", "name": "collision"}])
        self.assertFalse(saved["cleanup"]["verified"])

    def test_create_response_captured_uid_permits_matching_owned_conditional_update(self):
        identity = self.resource_identity(uid="actual-create-response")
        value = self.service_resource()
        with mock.patch.object(self.cluster, "assert_owned"), \
                mock.patch.object(self.cluster, "resource_metadata", side_effect=[None, identity]), \
                mock.patch.object(self.cluster, "raw", return_value=json.dumps({"metadata": identity})):
            self.cluster.apply(self.cluster.kube, value)
        value["spec"]["selector"] = {"app": "updated"}
        with mock.patch.object(self.cluster, "assert_owned"), \
                mock.patch.object(self.cluster, "resource_metadata", return_value=identity), \
                mock.patch.object(hardening.subprocess, "run", return_value=subprocess.CompletedProcess(
                    [], 0, "service/owned", "")) as process:
            self.cluster.apply(self.cluster.kube, value)
        operations = json.loads(process.call_args.args[0][process.call_args.args[0].index("-p") + 1])
        self.assertEqual(operations[0], {"op": "test", "path": "/metadata/uid", "value": "actual-create-response"})
        self.assertEqual(operations[1]["value"], "1")
        self.assertEqual(self.cluster.resource_creates[("service", "owned")]["uid"], "actual-create-response")

    def test_unverified_namespaced_create_response_blocks_adoption_and_cascading_cleanup(self):
        for response in ("malformed-ack", subprocess.TimeoutExpired("synthetic-create", 1)):
            cluster = hardening.Kubectl(self.options, self.namespace, self.owner)
            cluster.uid, cluster.create_attempted = "uid-1", True
            with self.subTest(response=type(response).__name__), mock.patch.object(cluster, "assert_owned"), \
                    mock.patch.object(cluster, "resource_metadata", return_value=None), \
                    mock.patch.object(cluster, "raw", side_effect=[response]) as raw:
                with self.assertRaises((AssertionError, subprocess.TimeoutExpired)):
                    cluster.apply(cluster.kube, self.service_resource())
                raw.assert_called_once()
            with mock.patch.object(cluster, "current_namespace", return_value=self.namespace_object()), \
                    mock.patch.object(cluster, "resource_metadata", return_value=self.resource_identity()), \
                    mock.patch.object(cluster, "raw") as raw:
                with self.assertRaisesRegex(AssertionError, "no captured create UID"):
                    cluster.cleanup()
                raw.assert_not_called()
            self.assertFalse(cluster.resource_uids)
            state = cluster.resource_creates[("service", "owned")]["state"]
            self.assertEqual(state, "unknown" if isinstance(response, Exception) else "acknowledged-unverified")

    def test_wait_cp_exec_postflight_replacement_aborts_reports_and_blocks_continuation(self):
        self.init_reports()
        commands = [args for args in self.pod_target_commands() if args[0] in ("wait", "cp", "exec")]
        for args in commands:
            for outcome in (0, 1, "timeout"):
                self.cluster.identity_failures.clear()
                self.cluster.resource_uids[("pod", "echo-client")] = "resource-uid"
                metadata = self.resource_identity()
                acted_on = []

                def process(command, **kwargs):
                    # Replacement happens after the identity preflight but before the verb acts.
                    metadata["uid"] = "same-owner-replacement"
                    acted_on.append(metadata["uid"])
                    if outcome == "timeout":
                        raise subprocess.TimeoutExpired(command, 1)
                    return subprocess.CompletedProcess(command, outcome, "success-on-replacement", "")

                with self.subTest(args=args, outcome=outcome), \
                        mock.patch.object(self.cluster, "current_namespace", return_value=self.namespace_object()), \
                        mock.patch.object(self.cluster, "resource_metadata", side_effect=lambda *a: copy.deepcopy(metadata)), \
                        mock.patch.object(hardening.subprocess, "run", side_effect=process) as calls, \
                        mock.patch.object(self.cluster, "raw") as raw:
                    self.cluster.uid, self.cluster.create_attempted = "uid-1", True
                    with self.assertRaisesRegex(AssertionError, "prior effects cannot be rolled back"):
                        self.runner.stage("postflight-" + args[0], lambda: self.cluster.run(
                            self.cluster.kube, "-n", self.namespace, *args))
                    with self.assertRaisesRegex(AssertionError, "refusing further access"):
                        self.cluster.run(self.cluster.kube, "-n", self.namespace, *args)
                    # Refuse Namespace deletion that would cascade-delete this replacement Pod.
                    with self.assertRaises(AssertionError):
                        self.cluster.cleanup()
                    raw.assert_not_called()
                    calls.assert_called_once()
                self.assertEqual(acted_on, ["same-owner-replacement"])
                saved = json.loads(self.options.output.read_text())
                self.assertEqual(saved["stages"][-1]["status"], "failed")
                self.assertFalse(saved["live_verified"])
                self.assertFalse(saved["identity_failures"][-1]["verified"])
                self.assertFalse(saved["identity_failures"][-1]["effects_rollback_verified"])
                self.runner.write(self.runner.directory / "cannot-pass.json", {"status": "passed"})
                self.assertEqual(json.loads((self.runner.directory / "cannot-pass.json").read_text())["status"], "failed")

    def test_wait_cp_exec_postflight_also_rejects_namespace_replacement(self):
        commands = [args for args in self.pod_target_commands() if args[0] in ("wait", "cp", "exec")]
        for args in commands:
            self.cluster.identity_failures.clear()
            self.cluster.uid = "uid-1"
            self.cluster.resource_uids[("pod", "echo-client")] = "resource-uid"
            current = self.namespace_object()

            def process(command, **kwargs):
                current["metadata"]["uid"] = "replaced-namespace-with-copied-owner"
                return subprocess.CompletedProcess(command, 0, "success", "")

            with self.subTest(args=args), mock.patch.object(self.cluster, "current_namespace", side_effect=lambda: current), \
                    mock.patch.object(self.cluster, "resource_metadata", return_value=self.resource_identity()), \
                    mock.patch.object(hardening.subprocess, "run", side_effect=process):
                with self.assertRaisesRegex(AssertionError, "Postflight identity unverified"):
                    self.cluster.run(self.cluster.kube, "-n", self.namespace, *args)
            self.assertEqual(self.cluster.uid, "uid-1")

    def test_namespaced_create_postflight_reports_already_written_namespace_race(self):
        self.cluster.uid = "uid-1"
        current = self.namespace_object()
        acted_on = []
        identity = self.resource_identity()

        def read(kind, name):
            if not acted_on:
                # GET returns absent, but another writer replaces the Namespace immediately after it.
                current["metadata"]["uid"] = "foreign-namespace"
                return None
            return identity

        def create(*args, **kwargs):
            acted_on.append(current["metadata"]["uid"])
            return json.dumps({"metadata": identity})

        with mock.patch.object(self.cluster, "current_namespace", side_effect=lambda: current), \
                mock.patch.object(self.cluster, "resource_metadata", side_effect=read), \
                mock.patch.object(self.cluster, "raw", side_effect=create):
            with self.assertRaisesRegex(AssertionError, "Postflight identity unverified"):
                self.cluster.apply(self.cluster.kube, self.service_resource())
        self.assertEqual(acted_on, ["foreign-namespace"])  # Explicitly do not pretend the write was prevented.
        self.assertEqual(self.cluster.resource_uids[("service", "owned")], "resource-uid")
        self.assertFalse(self.cluster.identity_failures[0]["effects_rollback_verified"])

    def test_fixed_safety_contract_is_in_every_report_and_never_live_verified(self):
        self.init_reports()
        self.runner.evidence = "live"  # Serialization test only; no deployment is performed.
        for status in ("running", "failed", "passed"):
            path = self.runner.directory / (status + ".json")
            self.runner.write(path, {"status": status, "safety_assumptions": {"live_verified": True},
                                     "safety_limitations": {"live_verified": True}})
            saved = json.loads(path.read_text())
            self.assertEqual(saved["safety_assumptions"], hardening.SAFETY_ASSUMPTIONS)
            self.assertEqual(saved["safety_limitations"], hardening.SAFETY_LIMITATIONS)
            self.assertFalse(saved["safety_assumptions"]["exclusive_write_access_verified"])
            self.assertFalse(saved["safety_assumptions"]["live_verified"])
            self.assertFalse(saved["safety_limitations"]["live_verified"])
            self.assertIn("TOCTOU", saved["safety_limitations"]["pod_operations"])
            self.assertIn("Namespace UID precondition", saved["safety_limitations"]["namespace_writes"])
            self.assertIn("concurrent administrators", saved["safety_limitations"]["ownership_guarantee"])

    def test_optional_cases_and_runid_validation(self):
        self.assertEqual(self.options.cases, hardening.CASES)
        for runid in ("../other", "UpperCase", "", "a" * 42):
            if not runid:
                continue  # Empty/omitted generates a random run ID.
            self.options.runid = runid
            with self.assertRaises(ValueError):
                hardening.Runner(self.options)
        with mock.patch.object(sys, "stderr"):
            for cases in ("jwt", "smoke,smoke", ""):
                with self.assertRaises(SystemExit):
                    hardening.parse_args(["--expected-server", "https://api.example.test", "--kubeconfig", "/unused", "--bundle", "/unused", "--build-started-at", "1",
                                          "--output", "/unused", "--cases", cases])
        parsed = hardening.parse_args(["--expected-server", "https://api.example.test", "--kubeconfig", "/unused", "--bundle", "/unused", "--build-started-at", "1",
                                      "--output", "/unused", "--cases", "traffic,smoke"])
        self.assertEqual(parsed.cases, ("smoke", "traffic"))


if __name__ == "__main__":
    unittest.main()
