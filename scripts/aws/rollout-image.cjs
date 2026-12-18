#!/usr/bin/env node
// Deploy a previously published image. Retain service-specific runtime settings.
const { execFileSync } = require("node:child_process");
const [service, image] = process.argv.slice(2);
if (!["core-app", "identity-service", "capture-service", "connector-service", "web"].includes(service) || !image) {
  throw new Error("Expected a service and a published ECR image");
}
const cluster = process.env.CLUSTER || "haawks-dev";
const region = process.env.AWS_REGION || "ap-southeast-2";
function aws(...args) {
  return JSON.parse(execFileSync(process.env.AWS || "aws", ["--region", region, ...args, "--output", "json"], { encoding: "utf8" }));
}
const name = "haawks-" + service;
const current = aws("ecs", "describe-services", "--cluster", cluster, "--services", name).services[0];
const {taskDefinition: definition} = aws("ecs", "describe-task-definition", "--task-definition", current.taskDefinition);
for (const field of ["taskDefinitionArn", "revision", "status", "requiresAttributes", "compatibilities", "registeredAt", "registeredBy", "deregisteredAt"]) delete definition[field];
const container = definition.containerDefinitions.find(c => c.name === service);
container.image = image;
if (service !== "web") {
  const port = container.portMappings[0].containerPort;
  // The Temurin image includes bash. Validate the HTTP response as well as TCP.
  const probe = "exec 3<>/dev/tcp/127.0.0.1/" + port +
    "; printf \"GET /actuator/health HTTP/1.0\\r\\nHost: localhost\\r\\n\\r\\n\" >&3; read -r proto status rest <&3; test \"$status\" = 200";
  container.healthCheck = { command: ["CMD", "/bin/bash", "-ec", probe], interval: 15, timeout: 5, retries: 5, startPeriod: 120 };
  container.logConfiguration ||= {logDriver:"awslogs", options:{"awslogs-group":"/ecs/haawks-dev","awslogs-region":region,"awslogs-stream-prefix":service}};
  if (service === "capture-service") {
    // This service needs V1 even when core has already populated the shared schema.
    container.environment = (container.environment || []).filter(e => e.name !== "SPRING_FLYWAY_BASELINE_VERSION");
    container.environment.push({name:"SPRING_FLYWAY_BASELINE_VERSION",value:"0"});
  }
  if (process.env.RDS_SECRET_STAGE) {
    const secret = aws("secretsmanager", "describe-secret", "--secret-id", process.env.SECRET_ID || "haawks/dev");
    if (!Object.values(secret.VersionIdsToStages).some(stages => stages.includes(process.env.RDS_SECRET_STAGE))) throw Error("RDS secret stage missing");
    const refs = new Map(container.secrets.map(s => [s.name, s]));
    for (const key of ["DB_URL", "DB_USER", "DB_PASS"]) refs.set(key, {name:key,valueFrom:secret.ARN+":"+key+":"+process.env.RDS_SECRET_STAGE+":"});
    for (const key of ["JWT_SECRET", "REDIS_HOST", "REDIS_PORT", "REDIS_PASSWORD", "REDIS_DB", "WASABI_ENDPOINT", "WASABI_BUCKET", "WASABI_REGION", "WASABI_ACCESS_KEY", "WASABI_SECRET_KEY"]) {
      if (service === "connector-service" && !key.startsWith("WASABI_")) continue;
      refs.set(key,{name:key,valueFrom:secret.ARN+":"+key+"::"});
    }
    refs.set("IDENTITY_JWT_SECRET",{name:"IDENTITY_JWT_SECRET",valueFrom:secret.ARN+":JWT_SECRET::"});
    if (service !== "capture-service" && service !== "connector-service") {
      for (const key of ["SMTP_HOST","SMTP_PORT","SMTP_USERNAME","SMTP_PASSWORD","SMTP_PROTOCOL","SMTP_AUTH","SMTP_STARTTLS","EMAIL_FROM","EMAIL_FROM_NAME","HAAKWS_EMAIL_ENABLED","HAAKWS_APP_BASE_URL","IDENTITY_OTP_ENABLED","HAAKWS_DEV_TEMP_PASSWORD_ENABLED","S3_ENDPOINT","S3_BUCKET"]) {
        refs.set(key,{name:key,valueFrom:secret.ARN+":"+key+"::"});
      }
    }
    container.secrets = [...refs.values()];
  }
}
const revision = aws("ecs", "register-task-definition", "--cli-input-json", JSON.stringify(definition)).taskDefinition.taskDefinitionArn;
aws("ecs", "update-service", "--cluster", cluster, "--service", name, "--task-definition", revision);
console.log(revision);
