locals {
  function_name       = "${var.name_prefix}-switch"
  lambda_role_name    = "${var.name_prefix}-lambda-switch"
  scheduler_role_name = "${var.name_prefix}-scheduler-switch"
  state_table_name    = "${local.function_name}-state"
}

data "archive_file" "switch" {
  type             = "zip"
  source_file      = "${path.module}/src/handler.py"
  output_path      = "${path.root}/.terraform/${local.function_name}.zip"
  output_file_mode = "0644"
}

resource "aws_cloudwatch_log_group" "switch" {
  name              = "/aws/lambda/${local.function_name}"
  retention_in_days = 14

  tags = { Name = local.function_name }
}

resource "aws_dynamodb_table" "switch" {
  name         = local.state_table_name
  billing_mode = "PAY_PER_REQUEST"
  hash_key     = "id"

  attribute {
    name = "id"
    type = "S"
  }

  tags = { Name = local.state_table_name }
}

resource "aws_lambda_function" "switch" {
  function_name    = local.function_name
  role             = aws_iam_role.lambda.arn
  runtime          = "python3.12"
  handler          = "handler.handler"
  filename         = data.archive_file.switch.output_path
  source_code_hash = data.archive_file.switch.output_base64sha256
  timeout          = 20

  # SNS와 Scheduler가 동시에 깨워도 트래픽 상태와 ALB 규칙을 한 실행에서 갱신한다.
  reserved_concurrent_executions = 1

  environment {
    variables = {
      LISTENER_RULE_ARN       = var.listener_rule_arn
      ONPREM_TARGET_GROUP_ARN = var.onprem_target_group_arn
      EKS_TARGET_GROUP_ARN    = var.eks_target_group_arn
      ALARM_NAMES             = jsonencode(var.alarm_names)
      TOPIC_ARN               = var.topic_arn
      STATE_TABLE_NAME        = aws_dynamodb_table.switch.name
      SLACK_NOTIFIER_ARN      = aws_lambda_function.slack_notify.arn
    }
  }

  depends_on = [aws_iam_role_policy.lambda]

  tags = { Name = local.function_name }
}

resource "aws_lambda_permission" "sns" {
  statement_id   = "AllowSwitchTopic"
  action         = "lambda:InvokeFunction"
  function_name  = aws_lambda_function.switch.function_name
  principal      = "sns.amazonaws.com"
  source_arn     = var.topic_arn
  source_account = var.account_id
}

resource "aws_sns_topic_subscription" "switch" {
  topic_arn = var.topic_arn
  protocol  = "lambda"
  endpoint  = aws_lambda_function.switch.arn

  depends_on = [aws_lambda_permission.sns]
}
