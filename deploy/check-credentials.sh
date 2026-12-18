#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"
file=${SERVICE_BATCH_ENV_FILE:-../.env}
if [[ ! -r "$file" ]]; then
    echo '서비스 환경 파일을 읽을 수 없습니다.' >&2
    exit 1
fi
# Compose env_file format is raw. Never source the file or print its contents.
awk -v check_flow="${1:-}" '
BEGIN {
    count = split("DB_USERNAME DB_PASSWORD INTERNAL_AUTH_HEADER_VALUE NAVER_API_CLIENT_ID NAVER_API_CLIENT_SECRET MATTERMOST_SYSTEM_BOT_TOKEN MATTERMOST_BOT_OUTGOING_WEBHOOK_TOKEN MATTERMOST_BOB_OUTGOING_WEBHOOK_TOKEN", keys, " ")
}
/^[A-Z_]+=/ {
    sub(/\r$/, "")
    pos = index($0, "=")
    name = substr($0, 1, pos - 1)
    values[name] = substr($0, pos + 1)
    occurrences[name]++
}
END {
    if (check_flow == "--stock-flow" || values["KIS_APPKEY"] != "" || values["KIS_APPSECRET"] != "") {
        keys[++count] = "KIS_APPKEY"
        keys[++count] = "KIS_APPSECRET"
        speed = values["STOCK_FLOW_REQUESTS_PER_SECOND"]
        if (occurrences["STOCK_FLOW_REQUESTS_PER_SECOND"] > 1 ||
                (speed != "" && (speed !~ /^[1-9][0-9]*$/ || speed + 0 > 18))) {
            print "설정 확인 필요 STOCK_FLOW_REQUESTS_PER_SECOND"
            failed = 1
        }
        budget = values["STOCK_FLOW_DAILY_BUDGET"]
        if (occurrences["STOCK_FLOW_DAILY_BUDGET"] > 1 ||
                (budget != "" && (budget !~ /^[1-9][0-9]*$/ || budget + 0 > 2147483647))) {
            print "설정 확인 필요 STOCK_FLOW_DAILY_BUDGET"
            failed = 1
        }
    }
    for (i = 1; i <= count; i++) {
        k = keys[i]
        if (occurrences[k] != 1 || values[k] ~ /^[[:space:]]*$/ || values[k] ~ /^[[:space:]"\047]|[[:space:]"\047]$/) {
            print "설정 확인 필요 " k
            failed = 1
        }
    }
    if (failed) exit 1
    print "필수 인증정보 항목 확인 완료"
}' "$file"
