FROM eclipse-temurin:8-jre-alpine
RUN sed -i 's/dl-cdn.alpinelinux.org/mirrors.aliyun.com/g' /etc/apk/repositories && \
    apk add --no-cache curl tzdata && \
    ln -sf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime && \
    echo "Asia/Shanghai" > /etc/timezone
WORKDIR /app

COPY niming-lite-config-center-example/target/*.jar app.jar

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --retries=3 \
    CMD curl -f http://localhost:8080/api/config/list || exit 1

ENTRYPOINT ["sh", "-c", "java \
    -XX:+UseG1GC \
    -XX:MaxGCPauseMillis=200 \
    -jar app.jar \
    --niming.lite.config.center.redis-host=${REDIS_HOST:-redis} \
    --niming.lite.config.center.redis-port=${REDIS_PORT:-6379} \
    --niming.lite.config.center.redis-password=${REDIS_PASSWORD:-} \
    --niming.lite.config.center.namespace=${NAMESPACE:-example} \
    --server.port=${SERVER_PORT:-8080}"]
