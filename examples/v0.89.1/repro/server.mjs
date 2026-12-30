// Local S3 (the repository's own e2e server) behind a counting proxy, plus the
// hono-kysely-pglite example server. No cloud account. Ctrl-C stops all of it.
import { spawn, spawnSync } from "node:child_process";
import { appendFileSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import http from "node:http";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { startLocalS3Server } from "../../../e2e/local/s3-server.ts";

const app = fileURLToPath(new URL("..", import.meta.url));
const root = path.resolve(app, "../..");
const serverDir = path.join(root, "examples-server/hono-kysely-pglite");
const run = path.join(app, "repro/.run");
rmSync(run, { recursive: true, force: true });
mkdirSync(run, { recursive: true });

const [API, STORAGE, S3] = [38070, 38071, 38072];
const vars = {
  HOT_UPDATER_ADMIN_TOKEN: "local-repro-token",
  HOT_UPDATER_APP_BASE_URL: `http://127.0.0.1:${API}/hot-updater`,
  HOT_UPDATER_E2E_PROVIDER_NAMESPACE: "repro",
  AWS_REGION: "us-east-1",
  AWS_S3_ENDPOINT: `http://127.0.0.1:${STORAGE}`,
  AWS_S3_METADATA_BUCKET: "repro",
  AWS_ACCESS_KEY_ID: "local",
  AWS_SECRET_ACCESS_KEY: "local-secret",
};
writeFileSync(
  path.join(app, ".env.hotupdater"),
  Object.entries(vars).map(([k, v]) => `${k}=${v}\n`).join(""),
);

const s3 = await startLocalS3Server({ port: S3, dataDir: path.join(run, "s3") });
await fetch(`http://127.0.0.1:${S3}/repro`, { method: "PUT" });
const log = path.join(run, "requests.ndjson");
const proxy = http
  .createServer((req, res) => {
    const upstream = http.request(
      { port: S3, host: "127.0.0.1", method: req.method, path: req.url, headers: req.headers },
      (reply) => {
        let bytes = 0;
        reply.on("data", (data) => (bytes += data.length));
        reply.on("end", () =>
          appendFileSync(
            log,
            `${JSON.stringify({
              method: req.method,
              status: reply.statusCode,
              bytes,
              agent: req.headers["user-agent"],
              path: decodeURIComponent(req.url.split("?")[0]),
            })}\n`,
          ),
        );
        res.writeHead(reply.statusCode, reply.headers);
        reply.pipe(res);
      },
    );
    upstream.on("error", () => res.destroy());
    req.pipe(upstream);
  })
  .listen(STORAGE, "127.0.0.1");

const env = {
  ...process.env,
  ...vars,
  PORT: String(API),
  NODE_ENV: "production",
  HOT_UPDATER_E2E_LOCAL_PROVIDER: "1",
  TEST_DB_PATH: path.join(run, "database"),
};
const migrate = spawnSync(
  process.execPath,
  [path.join(root, "packages/hot-updater/dist/index.mjs"), "db", "migrate", "src/db.ts", "--yes"],
  { cwd: serverDir, env, stdio: "inherit" },
);
if (migrate.status !== 0) process.exit(1);
const server = spawn("node_modules/.bin/tsx", ["src/index.ts"], { cwd: serverDir, env, stdio: "inherit" });
const stop = async () => {
  server.kill("SIGTERM");
  proxy.close();
  await s3.stop();
  process.exit(0);
};
process.on("SIGINT", stop);
process.on("SIGTERM", stop);
server.on("exit", stop);
