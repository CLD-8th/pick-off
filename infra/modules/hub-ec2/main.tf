locals {
  hub_name = "${var.name_prefix}-wg-hub"
}

data "aws_ssm_parameter" "ubuntu_ami" {
  name            = var.ami_ssm_parameter_name
  with_decryption = false
}

data "aws_iam_policy_document" "ec2_trust" {
  statement {
    actions = ["sts:AssumeRole"]

    principals {
      type        = "Service"
      identifiers = ["ec2.amazonaws.com"]
    }
  }
}

resource "aws_iam_role" "hub" {
  name                 = local.hub_name
  assume_role_policy   = data.aws_iam_policy_document.ec2_trust.json
  permissions_boundary = var.permissions_boundary_arn

  tags = { Name = local.hub_name }
}

resource "aws_iam_role_policy_attachment" "ssm" {
  role       = aws_iam_role.hub.name
  policy_arn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

resource "aws_iam_instance_profile" "hub" {
  name = local.hub_name
  role = aws_iam_role.hub.name

  tags = { Name = local.hub_name }
}

resource "aws_security_group" "hub" {
  name        = "${local.hub_name}-sg"
  description = "WireGuard hub"
  vpc_id      = var.vpc_id

  tags = { Name = "${local.hub_name}-sg" }
}

resource "aws_vpc_security_group_ingress_rule" "wireguard" {
  for_each = toset(nonsensitive(keys(var.wireguard_source_cidrs)))

  security_group_id = aws_security_group.hub.id
  description       = "WireGuard from on-premises workers"
  cidr_ipv4         = var.wireguard_source_cidrs[each.key]
  ip_protocol       = "udp"
  from_port         = var.wireguard_port
  to_port           = var.wireguard_port

  tags = { Name = "${local.hub_name}-sg-wg-ingress" }
}

# SSM은 HTTPS를 사용하고 Ubuntu 패키지 저장소는 HTTP 또는 HTTPS를 사용한다.
resource "aws_vpc_security_group_egress_rule" "web" {
  for_each = {
    http  = 80
    https = 443
  }

  security_group_id = aws_security_group.hub.id
  description       = "SSM and Ubuntu package downloads"
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = each.value
  to_port           = each.value

  tags = { Name = "${local.hub_name}-sg-${each.key}-egress" }
}

resource "aws_instance" "hub" {
  ami                         = data.aws_ssm_parameter.ubuntu_ami.insecure_value
  instance_type               = var.instance_type
  subnet_id                   = var.subnet_id
  vpc_security_group_ids      = [aws_security_group.hub.id]
  iam_instance_profile        = aws_iam_instance_profile.hub.name
  associate_public_ip_address = false
  source_dest_check           = false

  user_data = <<-USER_DATA
    #!/bin/sh
    set -eu

    printf '%s\n' 'net.ipv4.ip_forward = 1' > /etc/sysctl.d/99-wireguard-forwarding.conf
    sysctl -p /etc/sysctl.d/99-wireguard-forwarding.conf
  USER_DATA

  metadata_options {
    http_endpoint = "enabled"
    http_tokens   = "required"
  }

  root_block_device {
    volume_type = "gp3"
    encrypted   = true

    tags = { Name = "${local.hub_name}-root" }
  }

  # 공개 AMI 파라미터의 갱신으로 허브가 교체되어 WireGuard 키가 유실되는 일을 방지한다.
  # EIP 연결 뒤 AWS provider가 확인한 공인 IP도 허브 교체 판단에서 제외한다.
  lifecycle {
    ignore_changes = [ami, associate_public_ip_address]
  }

  tags = { Name = local.hub_name }

  depends_on = [aws_iam_role_policy_attachment.ssm]
}

# EC2가 교체될 때 고정 공인 주소를 새 인스턴스에 다시 연결할 수 있게 할당을 분리한다.
resource "aws_eip" "hub" {
  domain = "vpc"

  tags = { Name = "${local.hub_name}-eip" }
}

resource "aws_eip_association" "hub" {
  allocation_id = aws_eip.hub.id
  instance_id   = aws_instance.hub.id
}
