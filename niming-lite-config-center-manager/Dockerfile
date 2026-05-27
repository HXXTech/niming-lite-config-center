# ========== 构建阶段 ==========
# 使用阿里云 Dragonwell 镜像（国内可访问，兼容 OpenJDK 8）
FROM registry.cn-hangzhou.aliyuncs.com/dragonwell/dragonwell:8-anolis AS builder
WORKDIR /app

# 安装 Maven
RUN yum install -y maven && ln -s /usr/share/maven/bin/mvn /usr/bin/mvn

# 1. 复制所有 pom.xml（利用 Docker 缓存层，pom 不变则跳过下载）
COPY pom.xml .
COPY niming-lite-config-center-common/pom.xml     niming-lite-config-center-common/
COPY niming-lite-config-center-security/pom.xml   niming-lite-config-center-security/
COPY niming-lite-config-center-security-tool/pom.xml niming-lite-config-center-security-tool/
COPY niming-lite-config-center-core/pom.xml       niming-lite-config-center-core/
COPY niming-lite-config-center-manager/pom.xml    niming-lite-config-center-manager/

RUN mvn dependency:go-offline -B -q

# 2. 复制所有源码
COPY niming-lite-config-center-common/src      niming-lite-config-center-common/src
COPY niming-lite-config-center-security/src    niming-lite-config-center-security/src
COPY niming-lite-config-center-security-tool/src niming-lite-config-center-security-tool/src
COPY niming-lite-config-center-core/src        niming-lite-config-center-core/src
COPY niming-lite-config-center-manager/src     niming-lite-config-center-manager/src

# 3. 只构建 manager（-am 自动构建依赖模块）
RUN mvn clean package -pl niming-lite-config-center-manager -am -DskipTests -B -q

# ========== 运行阶段 ==========
FROM registry.cn-hangzhou.aliyuncs.com/dragonwell/dragonwell:8-anolis
RUN yum install -y curl && yum clean all
WORKDIR /app

COPY --from=builder /app/niming-lite-config-center-manager/target/*.jar app.jar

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
