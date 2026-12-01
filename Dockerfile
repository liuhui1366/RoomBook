FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /work
COPY platform/pom.xml platform/pom.xml
COPY src src
COPY platform/src/main platform/src/main
RUN mvn -B -ntp -f platform/pom.xml -Dmaven.test.skip=true package

FROM eclipse-temurin:17-jre
RUN apt-get update && apt-get install -y --no-install-recommends python3 && rm -rf /var/lib/apt/lists/*
ENV ROOMBOOK_PYTHON=/usr/bin/python3
WORKDIR /app
COPY mail_delivery.py .
COPY --from=build /work/platform/target/roombook-platform-*.jar app.jar
USER 10001:10001
ENTRYPOINT ["java", "-jar", "app.jar"]
