# The JAR is the same on every platform, so build it once on the platform of the builder
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-17 AS builder

WORKDIR /app

# Try a mirror before Maven Central, which throttles GitHub runners
COPY .mvn/ci-settings.xml ./.mvn/ci-settings.xml
ENV MAVEN_ARGS="-gs .mvn/ci-settings.xml -Daether.connector.http.retryHandler.count=8 -Daether.transport.http.retryHandler.count=8"

# Copy all pom.xml files so Maven can parse the multi-module structure
COPY pom.xml ./pom.xml
COPY dokimos-bom/pom.xml ./dokimos-bom/pom.xml
COPY dokimos-core/pom.xml ./dokimos-core/pom.xml
COPY dokimos-junit/pom.xml ./dokimos-junit/pom.xml
COPY dokimos-langchain4j/pom.xml ./dokimos-langchain4j/pom.xml
COPY dokimos-spring-ai/pom.xml ./dokimos-spring-ai/pom.xml
COPY dokimos-spring-ai-agent/pom.xml ./dokimos-spring-ai-agent/pom.xml
COPY dokimos-spring-ai-alibaba/pom.xml ./dokimos-spring-ai-alibaba/pom.xml
COPY dokimos-openai/pom.xml ./dokimos-openai/pom.xml
COPY dokimos-mcp-client/pom.xml ./dokimos-mcp-client/pom.xml
COPY dokimos-koog/pom.xml ./dokimos-koog/pom.xml
COPY dokimos-adk-java/pom.xml ./dokimos-adk-java/pom.xml
COPY dokimos-adk-kotlin/pom.xml ./dokimos-adk-kotlin/pom.xml
COPY dokimos-kotlin/pom.xml ./dokimos-kotlin/pom.xml
COPY dokimos-server-client/pom.xml ./dokimos-server-client/pom.xml
COPY dokimos-server-client/src ./dokimos-server-client/src
COPY dokimos-langfuse/pom.xml ./dokimos-langfuse/pom.xml
COPY dokimos-server/pom.xml ./dokimos-server/pom.xml
COPY dokimos-examples/pom.xml ./dokimos-examples/pom.xml
COPY dokimos-mcp-server/pom.xml ./dokimos-mcp-server/pom.xml

# Download dependencies (cached layer)
RUN mvn dependency:go-offline -pl dokimos-server -am -q || true

# Copy source code needed for the server
COPY dokimos-core/src ./dokimos-core/src
COPY dokimos-server/src ./dokimos-server/src
COPY dokimos-server/frontend ./dokimos-server/frontend

# Build the application
RUN mvn clean package -pl dokimos-server -am -DskipTests

# Extract only the Spring Boot fat JAR
RUN find dokimos-server/target -maxdepth 1 -name "dokimos-server-*.jar" \
    ! -name "*-sources.jar" ! -name "*-javadoc.jar" \
    | head -1 | xargs -I{} cp {} /app/app.jar

# Runtime stage
FROM eclipse-temurin:17-jre

WORKDIR /app

# Install curl for healthcheck
RUN apt-get update && apt-get install -y --no-install-recommends curl && \
    rm -rf /var/lib/apt/lists/*

# Create non-root user
RUN groupadd -r dokimos && useradd -r -g dokimos dokimos

COPY --from=builder /app/app.jar app.jar

RUN chown -R dokimos:dokimos /app

USER dokimos

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=3s --start-period=10s --retries=3 \
    CMD curl -f http://localhost:8080/actuator/health || exit 1

ENTRYPOINT ["java", "-jar", "app.jar"]
