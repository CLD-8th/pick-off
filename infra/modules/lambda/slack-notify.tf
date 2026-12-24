locals {
  slack_notifier_name = "${local.function_name}-slack-notify"
}

data "archive_file" "slack_notify" {
  type             = "zip"
  source_file      = "${path.module}/src/slack_notify.py"
  output_path      = "${path.root}/.terraform/${local.slack_notifier_name}.zip"
  output_file_mode = "0644"
}

resource "aws_cloudwatch_log_group" "slack_notify" {
  name              = "/aws/lambda/${local.slack_notifier_name}"
  retention_in_days = 14

  tags = { Name = local.slack_notifier_name }
}

resource "aws_iam_role" "slack_notify" {
  name                 = local.slack_notifier_name
  permissions_boundary = var.permissions_boundary_arn
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "sts:AssumeRole"
      Principal = { Service = "lambda.amazonaws.com" }
    }]
  })

  tags = { Name = local.slack_notifier_name }
}

resource "aws_iam_role_policy" "slack_notify" {
  name = "${local.slack_notifier_name}-delivery"
  role = aws_iam_role.slack_notify.name

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid      = "ReadDeployWebhook"
        Effect   = "Allow"
        Action   = "secretsmanager:GetSecretValue"
        Resource = var.slack_webhook_secret_arn
      },
      {
        Sid      = "WriteNotificationLogs"
        Effect   = "Allow"
        Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = "${aws_cloudwatch_log_group.slack_notify.arn}:log-stream:*"
      }
    ]
  })
}

resource "aws_lambda_function" "slack_notify" {
  function_name    = local.slack_notifier_name
  role             = aws_iam_role.slack_notify.arn
  runtime          = "python3.12"
  handler          = "slack_notify.handler"
  filename         = data.archive_file.slack_notify.output_path
  source_code_hash = data.archive_file.slack_notify.output_base64sha256
  timeout          = 10

  environment {
    variables = {
      ROUTING_NAME_PREFIX      = var.name_prefix
      SLACK_WEBHOOK_SECRET_ARN = var.slack_webhook_secret_arn
    }
  }

  depends_on = [aws_iam_role_policy.slack_notify]

  tags = { Name = local.slack_notifier_name }
}
