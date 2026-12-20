FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml config.properties ./
COPY src/main src/main
RUN mvn -B -ntp -Dmaven.test.skip=true package && \
    sed -i 's/^listen.host=.*/listen.host=0.0.0.0/' config.properties

FROM eclipse-temurin:17-jre
LABEL org.opencontainers.image.source="https://github.com/Bwllvv/shortlink-java"
WORKDIR /app
RUN mkdir data && chown 10001:10001 data
COPY --from=build /build/target/shortlink.jar /build/config.properties ./
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java","-jar","shortlink.jar","serve"]
