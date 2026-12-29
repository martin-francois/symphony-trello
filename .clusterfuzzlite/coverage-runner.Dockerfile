FROM gcr.io/oss-fuzz-base/clusterfuzzlite-run-fuzzers:v1@sha256:ed80eb36f9bd83883399aa3f01f3a88cecb536339ee5a98a8c3171850c667c08

ARG JACOCO_VERSION

# ClusterFuzzLite's v1 runner bundles JaCoCo 0.8.7, which cannot instrument Java 25 bytecode.
COPY org.jacoco.agent-*-runtime.jar /opt/jacoco-agent.jar
COPY org.jacoco.cli-*-nodeps.jar /opt/jacoco-cli.jar

RUN test -n "$JACOCO_VERSION" \
    && java -jar /opt/jacoco-cli.jar version | grep -Eq "^${JACOCO_VERSION}(\\.|$)"

# ClusterFuzzLite publishes its whole coverage folder, and the fuzzers' logs in it can show a finding.
# The new folder is one that the workflow encrypts when coverage fails.
RUN sed -i 's|^LOGS_DIR=.*|LOGS_DIR=/github/workspace/out/artifacts/coverage-logs|' "$(command -v coverage)" \
    && grep -qx 'LOGS_DIR=/github/workspace/out/artifacts/coverage-logs' "$(command -v coverage)"
