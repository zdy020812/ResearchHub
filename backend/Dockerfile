FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -B -DskipTests package
FROM eclipse-temurin:17-jre-jammy
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends curl ca-certificates fontconfig fonts-noto-cjk tzdata \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /app/target/researchhub-backend-0.1.0.jar app.jar
RUN mkdir -p /app/data/documents /app/data/avatars /app/data/community /app/data/im \
    && chown -R 10001:10001 /app/data
ENV DOCUMENT_STORAGE_ROOT=/app/data/documents
ENV AVATAR_STORAGE_ROOT=/app/data/avatars
ENV COMMUNITY_STORAGE_ROOT=/app/data/community
ENV IM_STORAGE_ROOT=/app/data/im
ENV HOME=/tmp
ENV JAVA_TOOL_OPTIONS="-Djava.awt.headless=true -Duser.home=/tmp"
USER 10001
ENTRYPOINT ["java", "-jar", "app.jar"]
