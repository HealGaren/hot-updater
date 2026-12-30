import { s3Storage } from "@hot-updater/aws";
import { bare } from "@hot-updater/bare";
import { standaloneRepository } from "@hot-updater/standalone";
import { defineConfig, secret } from "hot-updater";
import { insights, remoteConfig } from "hot-updater/plugins";

process.loadEnvFile(".env.hotupdater");

export default defineConfig({
  build: bare({ enableHermes: true }),
  storage: s3Storage({
    region: process.env.AWS_REGION!,
    endpoint: process.env.AWS_S3_ENDPOINT!,
    credentials: {
      accessKeyId: secret("AWS_ACCESS_KEY_ID"),
      secretAccessKey: secret("AWS_SECRET_ACCESS_KEY"),
    },
    bucketName: process.env.AWS_S3_METADATA_BUCKET!,
    basePath: process.env.HOT_UPDATER_E2E_PROVIDER_NAMESPACE,
    forcePathStyle: true,
  }),
  database: standaloneRepository({
    baseUrl: `${process.env.HOT_UPDATER_APP_BASE_URL}/admin`,
    commonHeaders: {
      Authorization: async () =>
        `Bearer ${await secret("HOT_UPDATER_ADMIN_TOKEN")()}`,
    },
  }),
  plugins: [insights(), remoteConfig()],
  updateStrategy: "appVersion",
});
