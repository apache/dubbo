# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Start the repackaged Boot 4 demo and invoke a Dubbo service over Tomcat."""

from pathlib import Path
import re
import socket
import subprocess
import tempfile
import time
from urllib.request import ProxyHandler, Request, build_opener


def verify(process, port, ready_file):
    deadline = time.monotonic() + 60
    while not ready_file.is_file():
        if process.poll() is not None:
            raise RuntimeError(f"Packaged application exited ({process.returncode})")
        if time.monotonic() >= deadline:
            raise RuntimeError("Packaged application did not become ready")
        time.sleep(0.2)

    client = build_opener(ProxyHandler({}))
    request = Request(
        f"http://127.0.0.1:{port}/boot4-triple-smoke",
        headers={"Accept": "text/plain"},
    )
    with client.open(request, timeout=5) as response:
        body = response.read(256).decode("utf-8")
        if (
            response.status != 200
            or response.headers.get_content_type() != "text/plain"
            or not re.fullmatch(r"dubbo-triple:4\.[^\s]+", body)
        ):
            raise RuntimeError(f"Unexpected Triple response: {response.status} {body!r}")
        print(f"Packaged Triple smoke passed: {body}")


def main():
    jar = Path(__file__).resolve().parent / "target" / "dubbo-demo-spring-boot4-triple.jar"
    if not jar.is_file():
        raise FileNotFoundError(f"Build the packaged demo first: {jar}")
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        port = reservation.getsockname()[1]
    with tempfile.TemporaryDirectory(prefix="dubbo-boot4-smoke-") as directory:
        log_path = Path(directory) / "app.log"
        ready_file = Path(directory) / "ready"
        with log_path.open("wb") as log:
            process = subprocess.Popen(
                [
                    "java", "-jar", str(jar),
                    f"--server.port={port}",
                    f"--smoke.ready-file={ready_file}",
                    "--server.address=127.0.0.1",
                    f"--dubbo.protocol.port={port}",
                    "--dubbo.protocol.name=tri",
                    "--dubbo.protocol.triple.servlet.enabled=true",
                    "--dubbo.protocol.triple.rest.enabled=true",
                    "--dubbo.registry.address=N/A",
                    "--dubbo.application.name=boot4-triple-smoke",
                    "--dubbo.application.qos-enable=false",
                    "--dubbo.tracing.enabled=false",
                ],
                cwd=directory,
                stdout=log,
                stderr=subprocess.STDOUT,
            )
            try:
                verify(process, port, ready_file)
            except Exception:
                print(log_path.read_text(encoding="utf-8", errors="replace"), flush=True)
                raise
            finally:
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait()


if __name__ == "__main__":
    main()
