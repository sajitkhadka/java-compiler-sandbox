# Image for the cluster (k8s-config/java-sandbox). Built by .github/workflows/deploy.yml on a vX.Y.Z tag.

FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -q dependency:go-offline
COPY src src
# Cloudflare caches .js/.css for hours whatever headers the app sends, so each build gets new asset addresses:
# "?v=dev" in the page becomes a hash of the files.
RUN cd src/main/resources/static && v=$(cat app.js app.css debug.js examples.js | sha256sum | cut -c1-12) \
    && sed -i "s/?v=dev/?v=$v/g" index.html && ! grep -q '?v=dev' index.html
RUN ./mvnw -B -q -DskipTests package && cp target/online-java-compiler-*.jar /app.jar

# The runtime needs a full JDK, not a JRE: submitted code is compiled here too. The runner role also needs util-linux
# (setpriv, prlimit, choom), which the base image has.
FROM eclipse-temurin:21-jdk
# The web pod runs as uid/gid 1000 (`ubuntu` in the base image). The runner pod overrides that: it starts each program as
# a user of its own. Both have a read-only root filesystem (see k8s-config/java-sandbox/java-sandbox-deployment.yaml).
COPY --from=build /app.jar /app.jar
USER 1000:1000
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app.jar"]
