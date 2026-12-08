FROM eclipse-temurin:21-jdk AS build
WORKDIR /build

# Önce yalnızca pom: kod değişince bağımlılıklar yeniden indirilmesin
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN ./mvnw -q -B dependency:go-offline

COPY src/ src/
# Testler Testcontainers ile Docker'a ihtiyaç duyuyor; build'den önce makinede çalıştırılıyor.
RUN ./mvnw -q -B -DskipTests package \
 && cp target/taskforge-*.jar app.jar \
 && java -Djarmode=tools -jar app.jar extract --layers --destination extracted

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 1001 --no-create-home taskforge
WORKDIR /app

# Az değişenden çok değişene doğru
COPY --from=build /build/extracted/dependencies/ ./
COPY --from=build /build/extracted/spring-boot-loader/ ./
COPY --from=build /build/extracted/snapshot-dependencies/ ./
COPY --from=build /build/extracted/application/ ./

USER taskforge
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
