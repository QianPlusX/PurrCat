#!/system/bin/sh
# Magpie 本地网关入口（免 Root PRoot）：在已安装的 Ubuntu 环境里前台运行 `magpie serve --web`。
set -eu
base="${GALIAIS_APP_FILES:-/data/user/0/com.galiais.agent/files}"
key="${MAGPIE_WEB_KEY:?missing MAGPIE_WEB_KEY}"
web="${MAGPIE_WEB_ADDR:-127.0.0.1:3430}"
addr="${MAGPIE_ADDR:-127.0.0.1:3425}"
bin="${MAGPIE_BIN:-/usr/local/bin/magpie}"
# 先清掉上一次运行残留的 magpie（应用被杀/崩溃后 proot 来不及回收），它可能按旧密钥占着 3425/3430，
# 导致新进程绑不上端口、App 探到旧实例健康、网页却要另一把密钥（显示 Sign in）。清干净后由本进程接管。
exec /system/bin/sh "$base/vm-runtime/run-proot.sh" /bin/sh -c '
pkill -x magpie 2>/dev/null || true
i=0
while pgrep -x magpie >/dev/null 2>&1 && [ "$i" -lt 20 ]; do sleep 0.1; i=$((i+1)); done
exec "$@"
' -- /usr/bin/env "MAGPIE_WEB_KEY=$key" "MAGPIE_ADDR=$addr" "$bin" serve "--web=$web"
