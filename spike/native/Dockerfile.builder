# nativeCompile 용 리눅스 빌더. GraalVM CE 25 위에 Gradle 툴체인(Java 17)용 JDK 17 을 얹는다.
# Gradle 은 JDK 17 로 돌고 컴파일도 17 로 하며, native-image 만 GRAALVM_HOME 의 GraalVM 25 를 쓴다.
FROM ghcr.io/graalvm/native-image-community:25
COPY --from=eclipse-temurin:17-jdk /opt/java/openjdk /opt/jdk17
ENV GRAALVM_HOME=/usr/lib64/graalvm/graalvm-community-java25 \
    JAVA_HOME=/opt/jdk17 \
    GRADLE_USER_HOME=/gradle
WORKDIR /work
ENTRYPOINT []
