import { spawn } from "node:child_process";
import { existsSync } from "node:fs";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as pause } from "node:timers/promises";

export async function until(check, description, timeout = 5_000) {
  const deadline = performance.now() + timeout;
  while (performance.now() < deadline) {
    const value = await check();
    if (value) return value;
    await pause(25);
  }
  throw new Error(`Timed out waiting for ${description}`);
}

export async function launchChrome(certificatePin) {
  const executable = process.env.PICKOFF_CHROME ?? [
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
    "/usr/bin/google-chrome", "/usr/bin/chromium"
  ].find(existsSync);
  if (!executable) throw new Error("Set PICKOFF_CHROME to a Chrome or Chromium executable.");
  const profile = await mkdtemp(join(tmpdir(), "pickoff-browser-"));
  const chrome = spawn(executable, [
    "--headless", ...(process.platform === "linux" ? ["--password-store=basic"] : []), "--remote-debugging-port=0", "--no-first-run", "--disable-background-networking",
    ...(certificatePin ? ["--ignore-certificate-errors-spki-list=" + certificatePin] : []),
    `--user-data-dir=${profile}`, "about:blank"
  ], { stdio: "ignore" });
  const exited = new Promise(resolve => {
    chrome.once("error", resolve);
    chrome.once("exit", resolve);
  });
  const close = async () => {
    chrome.kill();
    await exited;
    await rm(profile, { recursive: true, force: true, maxRetries: 4, retryDelay: 100 });
  };
  try {
    const port = await until(async () => {
      const file = await readFile(join(profile, "DevToolsActivePort"), "utf8").catch(() => "");
      return file.split("\n")[0];
    }, "Chrome's local DevTools port");
    return {
      close,
      async page() {
        const server = `http://127.0.0.1:${port}`;
        const target = await fetch(server + "/json/new?about:blank", { method: "PUT" }).then(r => r.json());
        const socket = new WebSocket(target.webSocketDebuggerUrl);
        await new Promise((resolve, reject) => {
          socket.addEventListener("open", resolve, { once: true });
          socket.addEventListener("error", reject, { once: true });
        });
        const requests = new Map();
        let sequence = 0;
        socket.addEventListener("message", event => {
          const reply = JSON.parse(event.data);
          const pending = requests.get(reply.id);
          if (!pending) return;
          requests.delete(reply.id);
          if (reply.error) pending.reject(new Error(reply.error.message));
          else pending.resolve(reply.result);
        });
        socket.addEventListener("close", () => {
          for (const request of requests.values()) request.reject(new Error("Chrome page closed"));
          requests.clear();
        });
        const send = (method, params = {}) => new Promise((resolve, reject) => {
          const id = ++sequence;
          requests.set(id, { resolve, reject });
          socket.send(JSON.stringify({ id, method, params }));
        });
        return {
          send,
          async close() {
            socket.close();
            await fetch(server + "/json/close/" + target.id);
          },
          async evaluate(fn, ...args) {
            const { result, exceptionDetails } = await send("Runtime.evaluate", {
              expression: `(${fn})(${args.map(arg => JSON.stringify(arg)).join(",")})`,
              returnByValue: true, awaitPromise: true
            });
            if (exceptionDetails) throw new Error(exceptionDetails.exception?.description ?? exceptionDetails.text);
            return result.value;
          },
          async key(key, code) {
            const event = { key, code: key, windowsVirtualKeyCode: code };
            await send("Input.dispatchKeyEvent", { type: "keyDown", ...event, text: key === "Enter" ? "\r" : "" });
            await send("Input.dispatchKeyEvent", { type: "keyUp", ...event });
          }
        };
      }
    };
  } catch (error) {
    await close();
    throw error;
  }
}
