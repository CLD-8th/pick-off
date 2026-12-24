# ==================================================
# Alert Lambda - Source Archive
# ==================================================

data "archive_file" "alert" {
  type             = "zip"
  source_file      = "${path.module}/src/handler.py"
  output_path      = "${path.root}/.terraform/${var.name_prefix}-alert.zip"
  output_file_mode = "0644"
}

# ==================================================
# Alert Lambda - CloudWatch Log Group
# ==================================================

resource "aws_cloudwatch_log_group" "alert" {
  name              = "/aws/lambda/${var.name_prefix}-alert"
  retention_in_days = 14

  tags = {
    Name  = "${var.name_prefix}-alert"
    Owner = var.owner
  }
}

# ==================================================
# Alert Lambda Function
# ==================================================

resource "aws_lambda_function" "alert" {
  function_name = "${var.name_prefix}-alert"
  role          = aws_iam_role.lambda.arn

  runtime = "python3.12"
  handler = "handler.handler"

  filename         = data.archive_file.alert.output_path
  source_code_hash = data.archive_file.alert.output_base64sha256

  timeout     = 20
  memory_size = 128

  environment {
    variables = {
      SLACK_SECRET_ARN = var.slack_alerts_secret_arn
    }
  }

  depends_on = [aws_iam_role_policy.lambda]

  tags = {
    Name  = "${var.name_prefix}-alert"
    Owner = var.owner
  }
}

# ==================================================
# Lambda Permission - SNS Invocation
# ==================================================

resource "aws_lambda_permission" "sns" {
  statement_id = "AllowAlertTopic"

  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.alert.function_name
  principal     = "sns.amazonaws.com"

  source_arn     = aws_sns_topic.alert.arn
  source_account = var.account_id
}
