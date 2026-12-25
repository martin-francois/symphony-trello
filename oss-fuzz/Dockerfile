# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

FROM eclipse-temurin:25.0.5.1_2-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS jdk

FROM gcr.io/oss-fuzz-base/base-builder-jvm@sha256:5c6be8666d498c3b7bc7ae51383d11ad92790e30d2e657659289013a072c1aeb

ARG SYMPHONY_TRELLO_REPO=https://github.com/martin-francois/symphony-trello.git
ARG SYMPHONY_TRELLO_REF=main

ENV JAVA_HOME=/opt/jdk-25
ENV PATH="$JAVA_HOME/bin:$PATH"

RUN apt-get update && apt-get install -y ca-certificates git && rm -rf /var/lib/apt/lists/*
COPY --from=jdk /opt/java/openjdk/ "$JAVA_HOME/"
RUN java -version

RUN git clone --depth=1 --branch "$SYMPHONY_TRELLO_REF" "$SYMPHONY_TRELLO_REPO" "$SRC/symphony-trello"
WORKDIR $SRC/symphony-trello
COPY build.sh $SRC/
