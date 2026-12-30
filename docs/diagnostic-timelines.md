# RPC and discovery diagnostics

The QoS commands `getDiagnostics`, `enableDiagnostics`, and `exportDiagnostics`
query a local application's bounded diagnostic recorder. They require the
existing QoS private permission.

```text
getDiagnostics com.example.OrderService
enableDiagnostics com.example.OrderService 60 placeOrder
getDiagnostics com.example.OrderService call-<id>
exportDiagnostics com.example.OrderService call-<id>
exportDiagnostics status export-<id>
```

The service selector is the exact Dubbo service key, including group and
version. Use `--app <applicationId>` before the service selector for a different
application in the same process. `getDiagnostics --all` lists application IDs
and counters. The query exposes separate event and state cursors when more
records are available.

The recorder keeps failures, retry outcomes, and registry changes by default.
Detailed capture records successful stages as well and expires after the chosen
duration. A logical Dubbo or Triple call can include several transport
attempts. Consumer and provider evidence remains local to each application.
Query the provider's recorder with the consumer call ID to find related
provider records. Compare durations within each process because wall clocks
can differ. Requests, responses, and argument values are excluded.

For a Nacos update, find its `pushId` in discovery events and pass it in place of
the call ID. Use `-` for the service selector to include stages recorded before
the service was known. The same ID follows the Nacos callback through
notification dispatch or metadata resolution, Invoker conversion, and
publication. Rejections and coalesced pushes may end before publication.

## Automatic timeout archives

Set `dubbo.diagnostics.archive.timeouts=true` to queue a JSON archive when a
consumer call ends with a timeout. Setting `dubbo.diagnostics.archive.service`
to an exact service key limits detailed capture and archives to that service.
The archive location defaults to `~/.dubbo/diagnostics/timeouts` and can be set
with `dubbo.diagnostics.archive.directory`. The writer creates a subdirectory
for the running JVM.

The process-wide writer queue holds at most 16 pending jobs. Each archive is
limited to 2 MiB and the process directory retains up to 20 archives for at most
seven days, pruned on writes. The QoS snapshot reports completed, dropped, and
failed archive counts while archiving is enabled. Archives contain the retained
events for the call, so eviction or the snapshot limit can leave gaps. Detail
capture increases diagnostic work on successful calls as well.
