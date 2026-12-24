import json
import os
import logging
import urllib.request
import urllib.error
from datetime import datetime, timedelta, timezone
from urllib.parse import urlparse

import boto3


LOGGER = logging.getLogger(__name__)
LOGGER.setLevel(logging.INFO)

secretsmanager = boto3.client("secretsmanager")
KST = timezone(timedelta(hours=9))


def get_webhook_url():
    response = secretsmanager.get_secret_value(
        SecretId=os.environ["SLACK_SECRET_ARN"]
    )

    secret = json.loads(response["SecretString"])
    url = secret["url"]

    parsed = urlparse(url)

    if parsed.scheme != "https" or parsed.hostname != "hooks.slack.com":
        raise ValueError("Invalid Slack webhook URL")

    return url

def get_alarm_prefix(alarm_name):
    alarm_type = alarm_name.partition("-alert-")[2]

    if alarm_type.startswith("eks-"):
        return "[EKS]"

    elif alarm_type.startswith("onprem-"):
        return "[ONPREM]"

    elif alarm_type.startswith("elb-"):
        return "[ALB]"

    elif alarm_type.startswith(("weight-lambda-", "notification-")):
        return "[LAMBDA]"

    elif alarm_type.startswith("rds-"):
        return "[RDS]"

    return "[CLOUDWATCH]"

def format_message(message):
    # Heartbeat 메시지
    if message.get("type") == "heartbeat":
        return (
            "[Heartbeat] 운영 알림 시스템 정상\n"
            f"점검 시각: {datetime.now(KST):%Y-%m-%d %H:%M:%S} KST\n"
            "점검 주기: 30분"
        )

    # CloudWatch Alarm 메시지
    alarm_name = message["AlarmName"]
    new_state = message["NewStateValue"]
    old_state = message.get("OldStateValue", "")
    description = message.get("AlarmDescription") or "경보 설명 없음"
    original_reason = message.get("NewStateReason", "")

    prefix = get_alarm_prefix(alarm_name)

    # AWS 원본 경보 사유는 로그에 기록
    LOGGER.info(
        "Alarm: %s, Reason: %s",
        alarm_name,
        original_reason
    )

    # 공통 메시지 형식
    text = (
        f"{prefix} {alarm_name}\n"
        f"상태: {old_state} → {new_state}"
    )

    # 복구 알림은 사유 생략
    if new_state == "OK" and old_state == "ALARM":
        return text

    # 테스트 알림
    if original_reason.startswith("TEST:"):
        reason = original_reason

    # 장애 발생
    elif new_state == "ALARM":
        reason = description

    # 데이터 부족
    elif new_state == "INSUFFICIENT_DATA":
        reason = "경보 판단에 필요한 지표 부족"

    # 정상 상태 변경
    elif new_state == "OK":
        reason = "복구 조건 충족"

    else:
        reason = "경보 상태 변경"

    return f"{text}\n사유: {reason}"


def send_slack(webhook_url, message):
    payload = json.dumps(
        {"text": message},
        ensure_ascii=False
    ).encode("utf-8")

    request = urllib.request.Request(
        webhook_url,
        data=payload,
        headers={"Content-Type": "application/json"},
        method="POST"
    )

    try:
        with urllib.request.urlopen(request, timeout=5) as response:
            if response.status != 200:
                raise RuntimeError("Slack notification failed")

    except urllib.error.HTTPError as error:
        raise RuntimeError(
            f"Slack HTTP error: {error.code}"
        ) from None

    except (urllib.error.URLError, TimeoutError):
        raise RuntimeError(
            "Slack connection failed"
        ) from None


def handler(event, context):
    webhook_url = get_webhook_url()

    for record in event["Records"]:
        message = json.loads(record["Sns"]["Message"])

        text = format_message(message)
        send_slack(webhook_url, text)

        LOGGER.info("Slack notification sent successfully")

    return {"status": "success"}