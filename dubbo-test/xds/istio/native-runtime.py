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

"""Maven identity, runtime inventory and application command binding shared by native xDS runners."""

import argparse
import hashlib
import json
import pathlib
import re
import shutil
import tarfile
import time
import xml.etree.ElementTree as ET
import zipfile

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[2]
POM_NS = {"m": "http://maven.apache.org/POM/4.0.0"}
APPLICATION = "dubbo-xds-native-test-app"
APPLICATION_JAR = re.compile(re.escape(APPLICATION) + r"-\d[\w.+-]*\.jar")


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def manifest_fields(text):
    unfolded = text.replace("\r\n", "\n").replace("\n ", "")
    return dict(line.split(": ", 1) for line in unfolded.splitlines() if ": " in line)


def artifact(path):
    match = re.fullmatch(r"(.+?)-(\d[^/]*)\.jar", path.name)
    if not match:
        raise ValueError("Cannot identify dependency artifact: " + path.name)
    name, filename_version = match.groups()
    candidates = []
    with zipfile.ZipFile(path) as jar:
        for entry in jar.namelist():
            if re.fullmatch(r"META-INF/maven/[^/]+/[^/]+/pom.properties", entry):
                props = dict(line.split("=", 1) for line in jar.read(entry).decode("utf-8").splitlines()
                             if "=" in line and not line.startswith(("#", "!")))
                group, identity, version = (props.get(k) for k in ("groupId", "artifactId", "version"))
                if identity == name and version and group:
                    if filename_version != version and not filename_version.startswith(version + "-"):
                        raise ValueError("Filename/Maven version mismatch: " + path.name)
                    if name.startswith("dubbo-") and group != "org.apache.dubbo":
                        raise ValueError("Unexpected Dubbo Maven group: " + path.name)
                    candidates.append((group, identity, version))
    if len(set(candidates)) > 1:
        raise ValueError("Ambiguous Maven identity: " + path.name)
    if candidates:
        return candidates[0]
    # Some third-party jars omit Maven metadata; the filename is explicitly marked.
    if name.startswith("dubbo-"):
        raise ValueError("Dubbo jar is missing matching Maven provenance: " + path.name)
    return ("filename-only", name, filename_version)


def version_policy(root=None):
    """Read current source POMs, never stale target/effective POMs or generator versions.

    The imported BOM's own properties determine its managed runtime versions.
    Parent/application dependencyManagement entries take precedence over imports.
    Unlisted transitive io.grpc artifacts follow the BOM's single runtime family;
    a non-uniform BOM is rejected rather than guessing a transitive version.
    """
    root = ROOT if root is None else root
    paths = [root / "pom.xml", root / "dubbo-dependencies-bom/pom.xml",
             root / "dubbo-test/xds/pom.xml", root / "dubbo-xds/pom.xml"]
    parent, bom, app, xds = [ET.parse(path).getroot() for path in paths]

    def text(node, path):
        return node.findtext(path, default="", namespaces=POM_NS).strip()

    def properties(node):
        values = node.find("m:properties", POM_NS)
        return {} if values is None else {e.tag.rsplit("}", 1)[-1]: (e.text or "").strip() for e in values}

    def resolve(value, values):
        for _ in range(20):
            if "${" not in value:
                if not value:
                    raise ValueError("Missing POM version")
                return value
            value = re.sub(r"\$\{([^}]+)\}", lambda m: values.get(m[1], m[0]), value)
        raise ValueError("Unresolved/cyclic POM version: " + value)

    parent_props, bom_props = properties(parent), properties(bom)
    revision = resolve(text(parent, "m:version"), parent_props)
    parent_props.update({"project.version": revision, "pom.version": revision,
                         "project.parent.version": revision})
    if resolve(text(bom, "m:version"), bom_props) != revision:
        raise ValueError("Imported BOM does not match current root revision")
    bom_props.update({"project.version": revision, "pom.version": revision})
    imports = parent.findall("m:dependencyManagement/m:dependencies/m:dependency", POM_NS)
    if not any(text(d, "m:groupId") == "org.apache.dubbo" and text(d, "m:artifactId") == "dubbo-dependencies-bom"
               and text(d, "m:type") == "pom" and text(d, "m:scope") == "import"
               and resolve(text(d, "m:version"), parent_props) == revision for d in imports):
        raise ValueError("Current root must import its reactor dubbo-dependencies-bom")
    app_props = {**parent_props, **properties(app)}
    app_version = text(app, "m:version") or text(app, "m:parent/m:version")
    if text(app, "m:artifactId") != APPLICATION or resolve(app_version, app_props) != revision:
        raise ValueError("Application POM does not match current root revision")
    managed = {}
    for node, values in ((bom, bom_props), (parent, parent_props), (app, app_props)):
        for dependency in node.findall("m:dependencyManagement/m:dependencies/m:dependency", POM_NS):
            if text(dependency, "m:groupId") == "io.grpc":
                managed[text(dependency, "m:artifactId")] = resolve(text(dependency, "m:version"), values)
    if not managed or len(set(managed.values())) != 1:
        raise ValueError("Effective BOM must define one consistent gRPC runtime version")
    grpc = next(iter(managed.values()))
    required = set()
    for node, values in ((app, app_props), (xds, {**parent_props, **properties(xds)})):
        for dependency in node.findall("m:dependencies/m:dependency", POM_NS):
            if text(dependency, "m:groupId") != "io.grpc" or text(dependency, "m:scope") in ("test", "provided"):
                continue
            name, explicit = text(dependency, "m:artifactId"), text(dependency, "m:version")
            if (resolve(explicit, values) if explicit else managed.get(name)) != grpc:
                raise ValueError("gRPC dependency differs from the effective BOM: " + name)
            required.add(name)
    # Maven group alone is not reactor membership (hessian-lite shares Dubbo's
    # group). Walk declared modules, including profile modules, from source only.
    modules, visited = {}, {}

    def visit(path, inherited):
        path = path.resolve()
        if path in visited:
            return
        if not path.is_relative_to(root.resolve()):
            raise ValueError("Module escapes source root")
        node = ET.parse(path).getroot()
        values = {**inherited, **properties(node)}
        group = text(node, "m:groupId") or text(node, "m:parent/m:groupId") or "org.apache.dubbo"
        name = text(node, "m:artifactId")
        version = resolve(text(node, "m:version") or text(node, "m:parent/m:version"), values)
        values.update({"project.version": version, "pom.version": version})
        visited[path] = (node, values)
        key = group + ":" + name
        if key in modules and modules[key][0] != path:
            raise ValueError("Duplicate reactor identity: " + key)
        modules[key] = (path, node, values)
        for entry in node.findall(".//m:modules/m:module", POM_NS):
            visit(path.parent / entry.text.strip() / "pom.xml", values)

    visit(root / "pom.xml", parent_props)
    # The application is a profile module in the actual root; explicit inputs
    # also support small source fixtures without pretending external deps are modules.
    for path in paths[1:]:
        visit(path, bom_props if path == paths[1] else parent_props)
    external = {}
    for node, values in ((bom, bom_props), (parent, parent_props), (app, app_props)):
        for dependency in node.findall("m:dependencyManagement/m:dependencies/m:dependency", POM_NS):
            key = text(dependency, "m:groupId") + ":" + text(dependency, "m:artifactId")
            if key not in modules and text(dependency, "m:type") != "pom":
                external[key] = resolve(text(dependency, "m:version"), values)

    closure, external_required, seen_closure = set(), set(), set()

    def runtime_closure(key, excluded=frozenset()):
        marker = (key, excluded)
        if marker in seen_closure:
            return
        seen_closure.add(marker)
        path, node, values = modules[key]
        if key != "org.apache.dubbo:" + APPLICATION and text(node, "m:packaging") != "pom":
            closure.add(key)
        for dependency in node.findall("m:dependencies/m:dependency", POM_NS):
            if text(dependency, "m:scope") in ("test", "provided", "system") or text(dependency, "m:optional") == "true":
                continue
            identity = text(dependency, "m:groupId") + ":" + text(dependency, "m:artifactId")
            if identity not in modules and identity.startswith("org.apache.dubbo:") and identity not in excluded:
                if identity not in external:
                    raise ValueError("External Dubbo-group runtime dependency is not BOM-managed: " + identity)
                external_required.add(identity)
            if identity in modules and identity not in excluded:
                declared = text(dependency, "m:version")
                if declared and resolve(declared, values) != revision:
                    raise ValueError("Reactor runtime dependency differs from root revision: " + identity)
                exclusions = frozenset(text(e, "m:groupId") + ":" + text(e, "m:artifactId")
                    for e in dependency.findall("m:exclusions/m:exclusion", POM_NS))
                runtime_closure(identity, excluded | exclusions)

    runtime_closure("org.apache.dubbo:" + APPLICATION)
    # xds is indispensable even in intentionally minimal source fixtures.
    runtime_closure("org.apache.dubbo:dubbo-xds")
    return {"dubbo": revision, "grpc": grpc, "grpc_managed_artifacts": managed,
            "grpc_required_artifacts": sorted(required), "reactor_artifacts": sorted(modules),
            "reactor_required_artifacts": sorted(closure), "external_managed_artifacts": external,
            "external_required_artifacts": sorted(external_required),
            "pom_sources": [{"file": path.relative_to(root.resolve()).as_posix(), "sha256": sha256(path)}
                            for path in sorted(visited)]}


def application_jar(bundle, revision):
    candidates = sorted(p for p in bundle.glob(APPLICATION + "-*.jar")
                        if not p.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar")))
    if len(candidates) != 1:
        raise ValueError("Bundle must contain a unique application artifact; refusing old/multiple jars")
    jar = candidates[0]
    if jar.is_symlink() or not jar.is_file():
        raise ValueError("Supply a regular freshly built application jar, without symlinks")
    if not APPLICATION_JAR.fullmatch(jar.name) or artifact(jar) != ("org.apache.dubbo", APPLICATION, revision) or jar.name != APPLICATION + "-" + revision + ".jar":
        raise ValueError("Application jar does not match current root revision: " + jar.name)
    return jar


def inventory(bundle, build_started_at=None, root=None):
    if build_started_at is not None and not 0 < build_started_at <= time.time():
        raise ValueError("--build-started-at must be a past Unix timestamp")
    policy = version_policy(root)
    jar, lib = application_jar(bundle, policy["dubbo"]), bundle / "lib"
    if jar.is_symlink() or not jar.is_file() or lib.is_symlink() or not lib.is_dir():
        raise ValueError("Supply the freshly built application jar and lib directory")
    dependencies = sorted(lib.iterdir())
    if not dependencies or any(p.is_symlink() or not p.is_file() or p.suffix != ".jar" for p in dependencies):
        raise ValueError("lib must contain only regular dependency jars, without symlinks")
    seen, names, records = {}, set(), []
    for path in [jar] + dependencies:
        group, identity, version = artifact(path)
        key = (group, identity)
        if key in seen or identity in names:
            raise ValueError("Duplicate artifact (including multiple versions): " + identity)
        seen[key] = version
        names.add(identity)
        coordinate = group + ":" + identity
        reactor = coordinate in policy["reactor_artifacts"]
        if reactor and build_started_at is not None and path.stat().st_mtime < build_started_at:
            raise ValueError("Stale application/Dubbo jar: " + path.name)
        if not reactor and group == "org.apache.dubbo":
            if policy["external_managed_artifacts"].get(coordinate) != version:
                raise ValueError("External Dubbo-group dependency must match actual BOM: " + coordinate)
        records.append({"file": path.relative_to(bundle).as_posix(), "group": group, "artifact": identity,
                        "reactor": reactor,
                        "version": version, "identity_source": "filename" if group == "filename-only" else "maven",
                        "size": path.stat().st_size, "mtime": path.stat().st_mtime, "sha256": sha256(path)})
    if ("org.apache.dubbo", "dubbo-xds") not in seen:
        raise ValueError("Bundle is missing dubbo-xds")
    if any(entry["reactor"] and entry["version"] != policy["dubbo"] for entry in records):
        raise ValueError("Dubbo dependencies must match current root revision")
    if not set(policy["reactor_required_artifacts"]).issubset(group + ":" + name for group, name in seen):
        raise ValueError("Bundle is missing application reactor runtime closure (qos/config-api/rpc-dubbo required)")
    if not set(policy["external_required_artifacts"]).issubset(group + ":" + name for group, name in seen):
        raise ValueError("Bundle is missing BOM-managed external runtime dependencies")
    grpc = {entry["artifact"]: entry["version"] for entry in records if entry["group"] == "io.grpc"
            or (entry["group"] == "filename-only" and entry["artifact"].startswith("grpc-"))}
    if any(version != policy["grpc"] for version in grpc.values()):
        raise ValueError("gRPC dependencies must match effective BOM runtime version " + policy["grpc"])
    if not set(policy["grpc_required_artifacts"]).issubset(grpc):
        raise ValueError("Bundle is missing gRPC runtime dependencies declared by the current POMs")
    with zipfile.ZipFile(jar) as archive:
        fields = manifest_fields(archive.read("META-INF/MANIFEST.MF").decode("utf-8"))
    if fields.get("Main-Class") != "org.apache.dubbo.xds.test.NativeXdsApplication":
        raise ValueError("Unexpected application entry point")
    expected = {"lib/" + p.name for p in dependencies}
    actual = fields.get("Class-Path", "").split()
    if set(actual) != expected or len(actual) != len(expected):
        raise ValueError("Application manifest classpath does not exactly match lib")
    identity = [{k: entry[k] for k in ("file", "sha256")} for entry in records]
    runtime_hash = hashlib.sha256(json.dumps(identity, sort_keys=True).encode()).hexdigest()
    return {"sha256": runtime_hash, "files": records, "build_started_at": build_started_at,
            "application_jar": jar.name, "version_policy": policy,
            "build_jdk": fields.get("Build-Jdk-Spec", fields.get("Build-Jdk", "not-recorded"))}


def resolve_jar(bundle):
    """Standalone runners validate identity and classpath without claiming build freshness."""
    return bundle / inventory(bundle)["application_jar"]


def application_manifest(jar, image=None):
    if not APPLICATION_JAR.fullmatch(jar):
        raise ValueError("Invalid application jar name")
    template = (HERE / "native-application.yaml").read_text(encoding="utf-8")
    placeholder = "/runtime/" + APPLICATION + "-*.jar"
    if template.count(placeholder) != 3:
        raise ValueError("Expected exactly three native application commands")
    template = template.replace(placeholder, "/runtime/" + jar)
    if image:
        pinned_image(image)
        template, count = re.subn(r"(?m)^    image: eclipse-temurin@sha256:[a-f0-9]{64}$",
                                  "    image: " + image, template)
        if count != 3:
            raise ValueError("Unexpected native Pod image template")
    return template


IMAGE_COPY = "cp -R /opt/dubbo-xds/lib /opt/dubbo-xds/dubbo-xds-native-test-app-*.jar /runtime/"


def xds_overlay(bundle, runtime, archive):
    """Stage only the verified xDS module. All files are checked again before startup."""
    matches = [entry for entry in runtime["files"]
               if (entry["group"], entry["artifact"]) == ("org.apache.dubbo", "dubbo-xds")]
    if len(matches) != 1 or not re.fullmatch(r"lib/dubbo-xds-\d[\w.+-]*\.jar", matches[0]["file"]):
        raise ValueError("Expected exactly one dubbo-xds runtime jar")
    entry = matches[0]
    source = bundle / entry["file"]
    if source.is_symlink() or not source.is_file() or sha256(source) != entry["sha256"]:
        raise ValueError("Invalid xDS overlay source")
    with tarfile.open(archive, "w:gz") as output:
        output.add(source, arcname=entry["file"], recursive=False)


def pinned_image(value):
    if not re.fullmatch(r"[a-z0-9]+(?:[.-][a-z0-9]+)*(?::[0-9]+)?(?:/[a-z0-9]+(?:[._-][a-z0-9]+)*)+@sha256:[a-f0-9]{64}", value):
        raise ValueError("Supply a registry/repository@sha256:<64 lowercase hex digits> without a tag")
    return value


def check_image(pod, image):
    app = [container["image"] for container in pod["spec"]["containers"] if container["name"] == "app"]
    if app != [pinned_image(image)]:
        raise AssertionError("Pod does not use the selected runtime image")
    statuses = pod["status"]["containerStatuses"]
    ids = [status.get("imageID") for status in statuses if status["name"] == "app"]
    if len(ids) != 1 or not ids[0]:
        raise AssertionError("Pod runtime image identity not available")
    return ids[0]


def verify_runtime(output, records):
    lines = [line.split() for line in output.splitlines()]
    if any(len(line) != 2 or not re.fullmatch(r"[a-f0-9]{64}", line[0]) for line in lines):
        raise AssertionError("Malformed uploaded runtime hashes")
    actual = {line[1]: line[0] for line in lines}
    if len(actual) != len(lines) or actual != {"/runtime/" + item["file"]: item["sha256"] for item in records}:
        raise AssertionError("Uploaded runtime hash mismatch")
    return actual


def stage_bundle(bundle, destination, runtime):
    destination.mkdir()
    (destination / "lib").mkdir()
    for entry in runtime["files"]:
        source, target = bundle / entry["file"], destination / entry["file"]
        shutil.copyfile(source, target)
        if sha256(target) != entry["sha256"] or sha256(source) != entry["sha256"]:
            raise ValueError("Bundle changed during staging")


def image_context(bundle, destination, started):
    import yaml
    if started is None:
        raise ValueError("Build timestamp required")
    runtime = inventory(bundle, started)
    manifest = application_manifest(runtime["application_jar"])
    images = [container["image"] for doc in yaml.safe_load_all(manifest) if doc and doc["kind"] == "Pod"
              for container in doc["spec"]["containers"] if container["name"] == "app"]
    if len(images) != 3 or len(set(images)) != 1 or not re.fullmatch(r"eclipse-temurin@sha256:[0-9a-f]{64}", images[0]):
        raise ValueError("Expected one pinned JDK base image for the three application Pods")
    destination.mkdir()
    stage_bundle(bundle, destination / "bundle", runtime)
    (destination / "Dockerfile").write_text(
        "FROM " + images[0] + "\nCOPY bundle/ /opt/dubbo-xds/\n"
        + 'LABEL org.apache.dubbo.xds.runtime-sha256="' + runtime["sha256"] + '"\n', encoding="utf-8")
    return {"base": images[0], "runtime_sha256": runtime["sha256"], "files": len(runtime["files"])}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Prepare a minimal Docker build context for the native xDS test")
    parser.add_argument("--bundle", required=True, type=pathlib.Path)
    parser.add_argument("--context", required=True, type=pathlib.Path, help="New directory outside the source tree")
    parser.add_argument("--build-started-at", required=True, type=float)
    options = parser.parse_args()
    print(json.dumps(image_context(options.bundle, options.context, options.build_started_at), sort_keys=True))
