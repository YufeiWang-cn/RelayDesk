# RelayDesk · Local messaging sandbox

[简体中文](README.md) · **English** · [Platform setup](docs/launch.en.md) · [User guide](docs/guide.en.md) · [API examples in Chinese](docs/api.md)

RelayDesk simulates SMS, email and RCS campaigns on one computer. Choose a template, prepare a recipient list, switch roles for two reviews and simulate delivery. Inspect individual receipts, schedule a send or retry failed recipients. No real messages are sent. The demo roles do not authenticate users.

**Switch between English and Simplified Chinese (简体中文)** in the upper-right corner of the console. The current language is highlighted. You can also switch in a dialog without losing your edits. If local storage is available, your browser remembers your choice the next time you visit the same address.

[![Task dashboard with eight sample tasks, two in review, one ready to send and three completed](docs/images/console-en.png)](docs/images/console-en.png)

## Start

Use JDK 17, Maven 3.9, Node.js 22 LTS (22.12 or later) and the bundled npm. See [requirements and older system limits](docs/launch.en.md) for other supported versions. Clone or extract the project into a writable directory. Before upgrading an existing copy, stop the service and back up `data/`.

| Platform | Start in English from the project directory | Desktop entry |
| --- | --- | --- |
| Windows | `.\start.cmd --lang=en` | Double-click [start.cmd](start.cmd) |
| macOS Intel or Apple Silicon | `./start.command --lang=en` | Double-click [start.command](start.command) |
| Linux including Ubuntu and Debian | `sh ./start.sh --lang=en` | Run [start.sh](start.sh) in a terminal |

All platforms can use `node scripts/start.mjs --lang=en`. The first run downloads missing dependencies, builds the console, runs the Java tests and checks the packaged JAR. The launcher waits for recovery to finish before opening [the local workspace](http://127.0.0.1:8080). Keep the terminal open. Stop with Ctrl+C before changing the source or switching ports.

The first visit defaults to Simplified Chinese unless you specify a language at launch. The translated preview uses the same saved template and recipient data. User text, API values and CSV headers remain in their original form.

The launcher reuses a verified package when its inputs are unchanged. Use `--port=8081` to select another port, `--no-browser` for a terminal session, `--build-only` to stop after preparing the JAR, or `--rebuild` for a forced build. H2 data stays in the project’s `data/` directory. Only run one service per data directory.

## Try a five-recipient delivery

1. Select **Author**, choose **New task**, enter a name and select **SMS · Parcel pickup reminder**.
2. Select **Use sample**, then **Create draft**. Submit the draft for review.
3. Switch to **Reviewer** to approve, then **Verifier** to give final approval. Confirm each decision.
4. Switch back to **Author** and choose **Simulate delivery**. Open the receipts. Three recipients received the message, `demo-010` failed and `demo-013` was blocked.
5. Filter failed receipts to export the original CSV. Use **Retry failed deliveries** to create a draft for the failed recipient alone. Repeat both reviews before sending. Inspect **Delivery insights** to see how the retry affected the original task.

The [user guide](docs/guide.en.md) covers template dates, scheduling, rejection, revisions, uncertain writes, stale tabs, retry limits and recovery.

## Delivery insights

The sample data starts with 175 delivery attempts. Of those, 159 succeeded and 16 failed, for a delivery rate of 90.9%. Select a channel to see which tasks still have undelivered messages.

[![Delivery insights showing the delivery rate, channel breakdown, undelivered messages, expired tasks and scheduler status](docs/images/insights-en.png)](docs/images/insights-en.png)

## Build and verify

The Vue 3 console and Spring Boot service ship in one JAR. For a manual build and the complete browser suite, run these commands from the repository root.

```sh
node --test scripts/start.test.mjs
npm --prefix web ci
npm --prefix web run build
mvn -f server/pom.xml -Pweb clean verify
cd web
npx playwright install chromium --only-shell
npm run test:e2e
```

The browser tests use the packaged JAR with a separate in-memory database on port 18479. [GitHub Actions](.github/workflows/verify.yml) runs the full suite on Linux and exercises the platform launchers. To run a verified build directly from the project root, use `java -jar server/target/relaydesk-0.1.0.jar`. The default bind address is `127.0.0.1`.
