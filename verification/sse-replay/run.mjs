import assert from 'node:assert/strict';
import {mkdtemp, realpath, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';
import {connectCdp} from '../interoperability/inspector/cdp.mjs';
import {startProcess} from '../interoperability/inspector/process.mjs';
import {chromeArguments} from '../interoperability/inspector/web-probe.mjs';

if (process.argv.length !== 5) throw new Error('Usage: node run.mjs JAVA_EXECUTABLE CORE_JAR CHROME_EXECUTABLE');
const [java, jar, chrome] = await Promise.all(process.argv.slice(2).map(path => realpath(path)));
const dir = fileURLToPath(new URL('.', import.meta.url));
async function announced(stream, pattern, completion) {
  for await (const line of createInterface({input: stream})) {
    const match = pattern.exec(line);
    if (match) return match[1];
  }
  const result = await completion;
  throw new Error('Process exited during startup: ' + result.stderr);
}

async function verify(scenario) {
  const work = await mkdtemp(join(await realpath(tmpdir()), 'soklet-sse-browser-'));
  const options = {cwd: work, env: process.env, timeoutMs: 60000, maxOutputBytes: 1024 * 1024};
  const app = startProcess(java, ['-cp', jar, join(dir, 'ReplayRecovery.java'), join(dir, 'client.html'), scenario], options);
  let browser;
  let cdp;
  try {
    const url = await announced(app.child.stdout, /^OPEN (http:\/\/127\.0\.0\.1:[0-9]+\/)$/u, app.completion);
    browser = startProcess(chrome, chromeArguments(join(work, 'profile')).with(-1, url), options);
    const ws = await announced(browser.child.stderr, /DevTools listening on (ws:\/\/127\.0\.0\.1:[0-9]+\/devtools\/browser\/[a-zA-Z0-9-]+)/u, browser.completion);
    cdp = await connectCdp(ws);
    const result = await Promise.race([app.completion, browser.completion.then(result => {
      throw new Error('Browser exited before recovery completed: ' + result.stderr);
    })]);
    assert.equal(result.code, 0, result.stderr);
  } finally {
    try {
      if (cdp) {
        await cdp.send('Browser.close');
        cdp.close();
        await browser.completion;
      }
    } finally {
      try { if (browser) await browser.stop(); }
      finally {
        await app.stop();
        await rm(work, {recursive: true, force: true});
      }
    }
  }
}

await verify('delivered');
await verify('dropped');
await verify('unchanged');
console.log('Native EventSource recovered with a delivered signal, a dropped signal, and an unchanged snapshot cursor. Retried acknowledgements preserved a newer reset. Each stream received the next live event and stopped on HTTP 204.');
