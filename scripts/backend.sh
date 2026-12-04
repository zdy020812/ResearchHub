#!/usr/bin/env bash
set -euo pipefail
TASK_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [[ -f "$TASK_ROOT/.env" ]]; then
  set -a
  source "$TASK_ROOT/.env"
  set +a
fi
# 可复现回归测试时强制本地邮件捕获，不修改真实 QQ SMTP 配置。
if [[ "${USE_LOCAL_MAIL:-0}" == "1" ]]; then
  export MAIL_HOST=127.0.0.1 MAIL_PORT=1025 MAIL_USERNAME= MAIL_PASSWORD=
  export MAIL_AUTH=false MAIL_SSL=false MAIL_STARTTLS=false MAIL_FROM=no-reply@researchhub.local
  # 隔离系统配置与会话，避免数据库中启用的真实发件邮箱覆盖本地捕获器。
  export REDIS_PREFIX=researchhub:test:local-mail: MAIL_BOOTSTRAP_ENABLED=false
fi
# 本机默认 Java 8，优先选择已有的 JDK 17，不安装或修改系统 Java。
if [[ -x /usr/libexec/java_home ]]; then
  export JAVA_HOME="$(/usr/libexec/java_home -v 17)"
fi
export PATH="${JAVA_HOME:+$JAVA_HOME/bin:}$PATH"
cd "$TASK_ROOT/backend"
case "${1:-run}" in
  run) exec ./mvnw spring-boot:run ;;
  test) shift; exec ./mvnw test "$@" ;;
  package) shift; exec ./mvnw package "$@" ;;
  clean-package) shift; exec ./mvnw clean package "$@" ;;
  admin)
    [[ -n "${2:-}" ]] || { echo "Usage: $0 admin email@example.org"; exit 1; }
    ./mvnw -q -DskipTests package
    exec java -jar target/researchhub-backend-0.1.0.jar --spring.main.web-application-type=none "--init-admin=$2"
    ;;
  *) echo "Usage: $0 [run|test|package|clean-package|admin EMAIL]"; exit 1 ;;
esac
