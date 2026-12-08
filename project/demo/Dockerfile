FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /work
COPY libraries/ libraries/
RUN mvn -B -ntp -f libraries/pom.xml -DskipTests install
COPY demo/ demo/
RUN mvn -B -ntp -f demo/pom.xml -DskipTests package

FROM eclipse-temurin:21.0.8_9-jre-jammy
RUN mkdir -p /state && chown 10001:10001 /state && chmod 700 /state
COPY --from=build /work/demo/target/demo-producer-0.1.0.jar /app/demo.jar
USER 10001:10001
ENTRYPOINT ["java","-jar","/app/demo.jar"]
