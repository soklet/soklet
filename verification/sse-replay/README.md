# SSE replay recovery in a browser

From the core checkout on macOS or Linux, run the test against a built Soklet JAR with JDK 21+, Node.js 24+, and a local Chrome or Chromium executable.

```sh
node verification/sse-replay/run.mjs "$JAVA_HOME/bin/java" target/soklet-4.1.0.jar "$CHROME"
```

Each scenario starts two loopback listeners and an isolated headless browser. Two live writes fill the bounded SSE queue while the initializer selects a snapshot for an old cursor. The native `EventSource` reconnects after the overflow. In the first scenario the browser receives the application’s `resync` signal. In the second, live writes fill the replay queue again and discard that signal. After the second transient disconnect at the same committed cursor, the browser fetches the snapshot over HTTP.

In the third scenario, two keepalive comments fill the queue while the durable cursor stays at 4. The browser saves the snapshot at 4 and acknowledges its reset ID. The fixture records another reset for cursor 4 before the browser retries the first acknowledgement. The next connection receives the newer reset. After the browser saves and acknowledges that snapshot, it reopens at 4 and receives live update 5.

All three scenarios require viewer credentials for the snapshot and acknowledgement, retry a transient snapshot HTTP 503, and acknowledge the reset from the saved checkpoint. The acknowledgement endpoint also returns HTTP 503 after applying the first acknowledgement, so the browser repeats it with the same reset ID. Each follower receives the next live update and stops on a terminal HTTP 204.
