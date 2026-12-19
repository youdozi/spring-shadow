FROM maven:3.9.11-eclipse-temurin-17 AS build
WORKDIR /src
COPY pom.xml ./
COPY shadow-core shadow-core
COPY shadow-spring-boot-starter shadow-spring-boot-starter
COPY distributed-sample distributed-sample
COPY order-sample/pom.xml order-sample/pom.xml
COPY order-rest-sample/pom.xml order-rest-sample/pom.xml
COPY remote-source-sample/pom.xml remote-source-sample/pom.xml
COPY remote-target-sample/pom.xml remote-target-sample/pom.xml
COPY validation-sample/pom.xml validation-sample/pom.xml
COPY LICENSE ./
RUN mvn -B -ntp -C -Dshadow.boot.baseline=3.5.16 -pl distributed-sample -am -DskipTests package \
    && cp distributed-sample/target/distributed-sample-*.jar /demo.jar

FROM eclipse-temurin:17-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
COPY --from=build /demo.jar /demo.jar
COPY distributed-sample/demo-tls.sh /demo-tls.sh
COPY distributed-sample/demo-start.sh /demo-start.sh
ENTRYPOINT ["sh", "/demo-start.sh"]
