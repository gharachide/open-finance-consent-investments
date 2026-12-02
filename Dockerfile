# syntax=docker/dockerfile:1.7
# Uma imagem por serviço a partir do mesmo Dockerfile:
#   docker build --build-arg MODULE=ofci-api .          (ou MODULE=mock-transmitter)
#   docker build --target pki .                          (gera a PKI de desenvolvimento)
ARG MODULE=ofci-api

FROM eclipse-temurin:21-jdk AS sources
WORKDIR /workspace
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
RUN ./gradlew --version --no-daemon
COPY ofci-core ./ofci-core
COPY ofci-pki ./ofci-pki
COPY ofci-api ./ofci-api
COPY mock-transmitter ./mock-transmitter

FROM sources AS build
ARG MODULE
RUN --mount=type=cache,target=/root/.gradle ./gradlew :${MODULE}:bootJar --no-daemon -x test \
    && java -Djarmode=tools -jar ${MODULE}/build/libs/${MODULE}.jar extract --layers --launcher --destination /extracted

FROM sources AS pki-build
RUN --mount=type=cache,target=/root/.gradle ./gradlew :ofci-pki:installDist --no-daemon

# AC raiz "imitando a ICP-Brasil" + certificados do servidor e dos clientes (só para desenvolvimento)
FROM eclipse-temurin:21-jre AS pki
RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app app \
    && mkdir /certs && chown app:app /certs
COPY --from=pki-build /workspace/ofci-pki/build/install/ofci-pki /opt/ofci-pki
USER app
ENTRYPOINT ["/opt/ofci-pki/bin/ofci-pki", "/certs"]

FROM eclipse-temurin:21-jre AS app
RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app app
WORKDIR /app
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
USER app
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError" \
    PKI_DIR=/certs
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
