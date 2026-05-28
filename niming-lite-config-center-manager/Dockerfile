FROM crpi-8eijiv5yllm0mryb-vpc.cn-hangzhou.personal.cr.aliyuncs.com/niming_study/niming_study_image_hub:openjdk-8-jre-alpine
RUN sed -i 's/dl-cdn.alpinelinux.org/mirrors.aliyun.com/g' /etc/apk/repositories && \
    apk add --no-cache curl tzdata && \
    ln -sf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime && \
    echo "Asia/Shanghai" > /etc/timezone
WORKDIR /app

COPY niming-lite-config-center-manager/target/*.jar app.jar

EXPOSE 8081

HEALTHCHECK --interval=30s --timeout=5s --retries=3 \
    CMD curl -f http://localhost:8081/api/health || exit 1

ENTRYPOINT ["sh", "-c", "java \
    -XX:+UseG1GC \
    -XX:MaxGCPauseMillis=200 \
    -jar app.jar \
    --niming.lite.config.center.redis-host=${REDIS_HOST:-127.0.0.1} \
    --niming.lite.config.center.redis-port=${REDIS_PORT:-6379} \
    --niming.lite.config.center.redis-password=${REDIS_PASSWORD:-} \
    --niming.lite.config.center.namespace=${NAMESPACE:-default} \
    --server.port=${SERVER_PORT:-8081}"]
