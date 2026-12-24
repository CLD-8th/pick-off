## main.tf
# Secrets Manager 비밀 생성 — 비밀만 만들고 값은 콘솔에서 입력
# aws_secretsmanager_secret_version을 두지 않음 - 값을 Terraform에 넣으면 state 파일에 평문으로 남음

resource "aws_secretsmanager_secret" "this" {
  for_each = var.secrets

  name                    = "${var.name_prefix}/${each.key}"
  description             = each.value.description
  recovery_window_in_days = var.recovery_window_in_days

  tags = { Name = "${var.name_prefix}/${each.key}" }
}
