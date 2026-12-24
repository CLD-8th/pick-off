import json
import sys
import unittest
from pathlib import Path
from unittest.mock import patch
from urllib.error import HTTPError

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from src import slack_notify


URL = "https://hooks.slack.com/services/placeholder/team/test"
SECRET_ARN = "slack-deploy-secret"
EVENT = {"before": {"onprem": 70, "eks": 30}, "after": {"onprem": 20, "eks": 80}}


class SlackNotifications(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch.dict(slack_notify.os.environ, {
            "ROUTING_NAME_PREFIX": "test-prod",
            "SLACK_WEBHOOK_SECRET_ARN": SECRET_ARN,
        }))
        self.secrets = self.enterContext(patch.object(slack_notify, "secrets_client")).return_value
        self.secrets.get_secret_value.return_value = {"SecretString": URL}
        self.post = self.enterContext(patch.object(slack_notify, "urlopen"))

    def test_posts_weights_using_plain_url_or_json_url(self):
        self.post.return_value.__enter__.return_value.status = 200
        for format_name, value in (("plain", URL), ("json", json.dumps({"url": URL}))):
            with self.subTest(format=format_name):
                self.secrets.get_secret_value.reset_mock()
                self.post.reset_mock()
                self.secrets.get_secret_value.return_value = {"SecretString": value}

                self.assertIsNone(slack_notify.handler(EVENT, None))

                self.secrets.get_secret_value.assert_called_once_with(SecretId=SECRET_ARN)
                self.post.assert_called_once()
                request = self.post.call_args.args[0]
                self.assertEqual({"timeout": 3}, self.post.call_args.kwargs)
                self.assertEqual(URL, request.full_url)
                self.assertEqual("POST", request.get_method())
                self.assertEqual("application/json", request.get_header("Content-type"))
                self.assertEqual({
                    "text": "[test-prod] ALB 가중치 변경\n온프레미스:EKS 70:30 → 20:80",
                }, json.loads(request.data))

    def test_rejects_invalid_webhook_without_posting(self):
        for value in (json.dumps({"other": URL}), URL.replace("https:", "http:"),
                      URL.replace("hooks.slack.com", "example.test")):
            with self.subTest():
                self.secrets.get_secret_value.return_value = {"SecretString": value}
                with self.assertRaises(ValueError) as caught:
                    slack_notify.handler(EVENT, None)
                self.assertNotIn(value, str(caught.exception))
        self.post.assert_not_called()

    def test_http_and_network_errors_do_not_expose_webhook(self):
        failures = (
            (HTTPError(URL, 429, "Too Many Requests", {}, None), "HTTP 429"),
            (TimeoutError(f"Connection to {URL} timed out"), "Slack webhook request failed"),
        )
        for error, message in failures:
            with self.subTest(error_type=type(error).__name__):
                self.post.side_effect = error
                with self.assertRaisesRegex(RuntimeError, message) as caught:
                    slack_notify.handler(EVENT, None)
                self.assertNotIn(URL, str(caught.exception))
                self.assertTrue(caught.exception.__suppress_context__)
