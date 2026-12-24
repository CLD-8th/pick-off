import json
import os
from functools import lru_cache
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import Request, urlopen


@lru_cache(maxsize=1)
def secrets_client():
    import boto3

    return boto3.client("secretsmanager")


def read_webhook():
    response = secrets_client().get_secret_value(SecretId=os.environ["SLACK_WEBHOOK_SECRET_ARN"])
    value = response["SecretString"]
    try:
        value = json.loads(value)
    except json.JSONDecodeError:
        pass
    if isinstance(value, dict):
        value = value.get("url")
    if not isinstance(value, str):
        raise ValueError("Slack webhook secret must contain a URL")

    url = value.strip()
    try:
        parsed = urlsplit(url)
    except ValueError:
        raise ValueError("Invalid Slack webhook URL") from None
    if parsed.scheme != "https" or parsed.netloc != "hooks.slack.com" or not parsed.path.startswith("/services/"):
        raise ValueError("Invalid Slack webhook URL")
    return url


def format_weights(weights):
    onprem = weights["onprem"]
    eks = weights["eks"]
    if type(onprem) is not int or type(eks) is not int:
        raise ValueError("Weight notification requires integer weights")
    return f"{onprem}:{eks}"


def handler(event, _context):
    before = format_weights(event["before"])
    after = format_weights(event["after"])
    name = os.environ["ROUTING_NAME_PREFIX"]
    body = json.dumps({"text": f"[{name}] ALB 가중치 변경\n온프레미스:EKS {before} → {after}"}).encode("utf-8")
    url = read_webhook()
    try:
        request = Request(url, data=body, headers={"Content-Type": "application/json"}, method="POST")
        with urlopen(request, timeout=3) as response:
            status = response.status
    except HTTPError as error:
        raise RuntimeError(f"Slack webhook request failed (HTTP {error.code})") from None
    except Exception:
        raise RuntimeError("Slack webhook request failed") from None
    if status != 200:
        raise RuntimeError(f"Slack webhook request failed (HTTP {status})")
