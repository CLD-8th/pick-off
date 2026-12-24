# 신뢰 정책 — EC2 서비스가 이 역할을 맡음
data "aws_iam_policy_document" "ec2_trust" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["ec2.amazonaws.com"]
    }
  }
}

# RDS 비밀 읽기 — ARN 은 변수(data 루트 output) · 느낌표가 든 ARN 도 HCL 에서는 그냥 문자열
data "aws_iam_policy_document" "read_rds_secret" {
  statement {
    sid       = "ReadRdsSecretForK8sSecret"
    effect    = "Allow"
    actions   = ["secretsmanager:GetSecretValue"]
    resources = [var.rds_secret_arn]
  }
}

resource "aws_iam_role" "this" {
  name                 = "${var.name}-ec2-role"
  assume_role_policy   = data.aws_iam_policy_document.ec2_trust.json
  permissions_boundary = var.permissions_boundary_arn

  tags = { Name = "${var.name}-ec2-role" }
}

# Session Manager — SSH · 키 페어 없이 접속
resource "aws_iam_role_policy_attachment" "ssm" {
  role       = aws_iam_role.this.name
  policy_arn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

# 클러스터와 워크로드 주제의 인라인 정책 JSON 그대로 — eks:DescribeCluster · 조회 전용
resource "aws_iam_role_policy" "inventory" {
  name   = "eks-describe"
  role   = aws_iam_role.this.id
  policy = file("${path.module}/files/admin-ec2-role-policy.json")
}

resource "aws_iam_role_policy" "read_rds_secret" {
  name   = "read-rds-secret"
  role   = aws_iam_role.this.id
  policy = data.aws_iam_policy_document.read_rds_secret.json
}

resource "aws_iam_instance_profile" "this" {
  name = "${var.name}-ec2-profile"
  role = aws_iam_role.this.name
}

resource "aws_instance" "this" {
  ami                         = var.ami_id
  instance_type               = var.instance_type
  subnet_id                   = var.subnet_id
  vpc_security_group_ids      = [var.security_group_id]
  iam_instance_profile        = aws_iam_instance_profile.this.name
  associate_public_ip_address = false

  # 클러스터와 워크로드 주제의 user-data 파일 그대로 — kubectl · git 설치
  user_data                   = file("${path.module}/files/admin-ec2-user-data.sh")
  user_data_replace_on_change = true

  metadata_options {
    http_tokens = "required"
  }

  root_block_device {
    volume_type = "gp3"
    volume_size = 20
    encrypted   = true
  }

  tags = { Name = var.name }
}
