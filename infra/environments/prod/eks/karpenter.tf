# karpenter.tf
# Karpenter(노드 자동 확장)가 쓰는 AWS 리소스
# - 컨트롤러 IAM 역할 + Pod Identity 연결 (kube-system/karpenter)
# - 노드 IAM 역할 + Access Entry(EC2_LINUX) - Karpenter가 만든 EC2가 클러스터 노드로 참가
# - 중단 알림 SQS 큐 + EventBridge 규칙 5개
# 컨트롤러 · NodePool · EC2NodeClass는 Manifest 저장소(Argo CD)에서 설치
module "karpenter" {
  source  = "terraform-aws-modules/eks/aws//modules/karpenter"
  version = "~> 21.0"

  cluster_name = module.eks.cluster_name

  # ---- 컨트롤러 - Helm 차트의 ServiceAccount와 같은 이름으로 Pod Identity 연결
  namespace       = "kube-system"
  service_account = "karpenter"

  iam_role_name                     = "${local.name_prefix}-karpenter-controller-role"
  iam_role_use_name_prefix          = false
  iam_role_permissions_boundary_arn = local.boundary_arn
  # 컨트롤러 정책이 관리형 정책 크기 한도(6,144자)를 넘어 인라인 정책(10,240자)으로 생성
  enable_inline_policy       = true
  iam_policy_name            = "${local.name_prefix}-karpenter-controller-policy"
  iam_policy_use_name_prefix = false

  # ---- 노드 - EC2NodeClass의 spec.role에 이 이름을 적음
  # 기본 정책: AmazonEKSWorkerNodePolicy · AmazonEC2ContainerRegistryPullOnly · AmazonEKS_CNI_Policy
  node_iam_role_name                 = "${local.name_prefix}-karpenter-node-role"
  node_iam_role_use_name_prefix      = false
  node_iam_role_permissions_boundary = local.boundary_arn

  # ---- 중단 알림 - Helm values의 settings.interruptionQueue에 이 이름을 적음
  queue_name = "${local.name_prefix}-karpenter"
  # EventBridge 규칙 이름 = 접두사 + 이벤트 이름 + "-" + 무작위 26자 (최대 64자)
  # 가장 긴 이벤트 이름(InstanceStateChange, 19자) 기준으로 접두사는 18자 이하여야 함
  rule_name_prefix = "${local.name_prefix}-kp-"

  tags = local.tags
}
