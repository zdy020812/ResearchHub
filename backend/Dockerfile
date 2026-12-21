FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -B -DskipTests package
FROM eclipse-temurin:17-jre-jammy
WORKDIR /app
COPY --from=build /app/target/researchhub-backend-0.1.0.jar app.jar
RUN mkdir -p /app/data/documents /app/data/im && chown -R 10001:10001 /app/data
ENV DOCUMENT_STORAGE_ROOT=/app/data/documents
ENV IM_STORAGE_ROOT=/app/data/im
USER 10001
ENTRYPOINT ["java", "-jar", "app.jar"]
