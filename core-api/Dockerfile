FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /app

COPY mvnw pom.xml ./
COPY .mvn .mvn
RUN sed -i 's/\r$//' mvnw && chmod +x mvnw && ./mvnw -B dependency:go-offline

COPY src src
RUN ./mvnw -B -DskipTests package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

RUN addgroup -S campusslot && adduser -S campusslot -G campusslot
COPY --from=build /app/target/*.jar app.jar
RUN chown campusslot:campusslot app.jar
USER campusslot

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
