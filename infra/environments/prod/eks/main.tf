module "eks" {
  source  = "terraform-aws-modules/eks/aws"
  version = "~> 21.0"

  # ---- 1 단계 클러스터 구성 (콘솔 화면 ↔ 입력)
  name               = local.cluster_name
  kubernetes_version = var.kubernetes_version

  iam_role_name                 = "${local.name_prefix}-eks-cluster-role"
  iam_role_use_name_prefix      = false
  iam_role_permissions_boundary = local.boundary_arn

  authentication_mode = "API"
  # 실행 주체마다 생성자 Access Entry가 교체되는 문제 방지 - 관리자 접근은 아래 access_entries(관리용 EC2)로만
  enable_cluster_creator_admin_permissions = false

  create_kms_key    = false
  encryption_config = null

  # ---- 2 단계 네트워킹
  vpc_id     = local.net.vpc_id
  subnet_ids = local.net.private_subnet_ids

  endpoint_private_access = true
  endpoint_public_access  = false

  # 클러스터와 워크로드 주제의 STEP 7-a — 관리용 EC2 → 443
  # description 에는 영문 · 숫자 · ._-:/()#,@[]+=&;{}!$* 만 (">" · 한글 불가)
  security_group_additional_rules = {
    admin_https = {
      description              = "admin EC2 to kube-apiserver"
      protocol                 = "tcp"
      from_port                = 443
      to_port                  = 443
      type                     = "ingress"
      source_security_group_id = local.net.admin_sg_id
    }
  }

  # 관리용 EC2 → Pod 8080 (Pod IP 로 직접 curl)
  node_security_group_additional_rules = {
    admin_app = {
      description              = "admin EC2 to Pod 8080"
      protocol                 = "tcp"
      from_port                = 8080
      to_port                  = 8080
      type                     = "ingress"
      source_security_group_id = local.net.admin_sg_id
    }
  }

  # Karpenter 노드도 같은 노드 SG를 쓰도록 탐색 태그 (EC2NodeClass의 securityGroupSelectorTerms)
  # → ALB → Pod 8080 · 노드 → RDS 3306 · Valkey 6379 규칙이 Karpenter 노드에도 그대로 적용
  node_security_group_tags = {
    "karpenter.sh/discovery" = local.cluster_name
  }

  # ---- 3 단계 관찰성 — 제어 플레인 로깅 끔
  enabled_log_types           = []
  create_cloudwatch_log_group = false

  # IRSA 용 OIDC 공급자 — 만들지 않음 (Pod Identity 만 사용)
  enable_irsa = false

  # ---- 4 단계 애드온 — 콘솔 기본 4 + metrics-server + EBS CSI(Pod Identity 연결 포함)
  addons = {
    vpc-cni = {
      addon_version  = var.addon_versions["vpc-cni"]
      before_compute = true
    }
    eks-pod-identity-agent = {
      addon_version  = var.addon_versions["eks-pod-identity-agent"]
      before_compute = true
    }
    kube-proxy = { addon_version = var.addon_versions["kube-proxy"] }
    coredns = {
      addon_version        = var.addon_versions["coredns"]
      configuration_values = jsonencode({ topologySpreadConstraints = local.zone_spread.coredns })
    }
    metrics-server = {
      addon_version        = var.addon_versions["metrics-server"]
      configuration_values = jsonencode({ topologySpreadConstraints = local.zone_spread.metrics_server })
    }
    aws-ebs-csi-driver = {
      addon_version        = var.addon_versions["aws-ebs-csi-driver"]
      configuration_values = jsonencode({ controller = { topologySpreadConstraints = local.zone_spread.ebs_csi } })
      pod_identity_association = [
        {
          role_arn        = aws_iam_role.ebs_csi.arn
          service_account = "ebs-csi-controller-sa"
        }
      ]
    }
  }

  # ---- Access Entry — 관리용 EC2 역할 (STEP 6 의 코드 판) · 생성자는 위 enable_cluster_creator_admin_permissions
  access_entries = {
    admin_ec2 = {
      principal_arn = module.admin_ec2.role_arn
      type          = "STANDARD"

      policy_associations = {
        cluster_admin = {
          policy_arn = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSClusterAdminPolicy"
          access_scope = {
            type = "cluster"
          }
        }
      }
    }
  }

  # ---- Node Group (STEP 5 의 코드 판)
  eks_managed_node_groups = {
    app = {
      name            = "${local.name_prefix}-ng"
      use_name_prefix = false

      ami_type = "AL2023_x86_64_STANDARD"
      # 모듈 기본값(true)은 plan · apply 때마다 SSM의 최신 AMI를 읽어, 새 AMI가 나오면 노드를 롤링 교체함
      # 버전을 고정해 의도한 시점에만 AMI를 올림 (Karpenter 노드와 같은 버전 유지)
      use_latest_ami_release_version = false
      ami_release_version            = var.node_ami_release_version
      instance_types                 = [var.node_instance_type]
      capacity_type                  = "ON_DEMAND"

      min_size     = 0
      max_size     = 4
      desired_size = var.node_desired_size

      subnet_ids = local.net.private_subnet_ids

      labels = {
        role = "app"
      }

      iam_role_name                 = "${local.name_prefix}-eks-node-role"
      iam_role_use_name_prefix      = false
      iam_role_permissions_boundary = local.boundary_arn

      tags = local.tags
    }
  }

  tags = local.tags
}
