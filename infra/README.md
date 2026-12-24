# project3-team02-pickoff-infra

> **Pick-Off** — AWS 클라우드 인프라 Terraform 코드 저장소 (Team 02)

`Pick-Off` 서비스 구동을 위한 전체 AWS 인프라를 Terraform으로 정의하고 관리하는 인프라 저장소입니다.

---

## 디렉터리 및 모듈 구조


```text
project3-team02-pickoff-infra/
├── .github/workflows/         # Terraform Plan CI · Lambda CI
├── bootstrap/                 # 1. Terraform 원격 상태(Remote State) 백엔드
├── environments/
│   ├── prod/
│   │   ├── foundation/        # 2. 공통 인프라 - ECR, ACM, Secrets Manager (앱 비밀 값 · Slack Webhook)
│   │   ├── network/           # 3. 네트워크 - VPC, Subnet, NAT, Security Group, NACL
│   │   ├── data/              # 4. 데이터 저장소 - RDS MySQL, ElastiCache Valkey, 관측 데이터 S3 버킷
│   │   ├── eks/               # 5. 쿠버네티스 클러스터 - EKS, Node Group, IAM, Add-On, Admin EC2
│   │   │                      #    - Pod Identity (ESO · ALB Controller · EBS CSI · Karpenter · Loki · Thanos)
│   │   │                      #    - Karpenter용 IAM 역할 · 중단 알림 SQS 큐 · EventBridge 규칙
│   │   │                      #    - 팀원 역할별 Access Entry (viewer · operator)
│   │   ├── hybrid/            # 6. 하이브리드 아키텍처 - 허브 EC2, 터널 경로 및 SG 규칙
│   │   │                      #    - ALB, Target Group, Listener Rule, CloudWatch Alarm, SNS Topic, Lambda 함수
│   │   ├── dns/               # 7. 장애 조치 라우팅 (S3, CloudFront, Route 53)
│   │   └── alert/             # 8. 운영 모니터링 - CloudWatch Dashboard · Alarm, SNS Topic, Slack 알림 Lambda, 비상 이메일
│   └── shared/
│       └── ci/                # 9. GitHub Actions Terraform Plan CI 역할 (OIDC)
│
├── script/                    # 인프라 시작 · 중지, Karpenter 정지 · 재개, 러너 디스크 정리 스크립트
│
└── modules/                   # 루트에서 호출하는 재사용 가능한 Terraform 모듈
    ├── ecr/                   # 컨테이너 레지스트리
    ├── acm/                   # ACM 인증서
    ├── secrets-manager/       # Secrets Manager 비밀 (값은 콘솔에서 입력)
    ├── network/               # VPC 및 서브넷 구성
    ├── security/              # 보안 그룹 및 규칙
    ├── nacl/                  # Isolated 서브넷 NACL
    ├── rds-mysql/             # 관계형 데이터베이스
    ├── elasticache-valkey/    # 인메모리 캐시
    ├── s3/                    # 비공개 S3 버킷
    ├── admin-ec2/             # 클러스터 관리용 EC2 인스턴스
    ├── hub-ec2/               # WireGuard 허브 EC2, 터널 경로 및 보안 그룹 규칙
    ├── alb/                   # ALB, IP 대상 그룹 및 가중치 리스너 규칙
    ├── cloudwatch-sns/        # 온프레미스 지연·중단 CloudWatch 경보, 전환 SNS 토픽
    ├── lambda/                # ALB 가중치 전환, 상태 저장, Scheduler 호출 설정
    ├── failover-dns/          # S3 + CloudFront 장애 조치 DNS
    ├── alert/                 # 운영 CloudWatch 경보, 알림 · 비상 SNS 토픽, Slack 알림 Lambda, Heartbeat
    ├── cloudwatch-dashboard/  # ALB 대상 그룹별 요청 수 및 RDS · Valkey 지표 대시보드
    └── plan-ci-iam/           # CI 전용 OIDC 및 IAM 역할
```


---

## 👥 담당 역할 (Team 02)

| 팀원 | 담당 (Roots & Modules) | 코드 외 작업 |
| :--- | :--- | :--- |
| 김도현 | • 루트: `network`, `data`<br>• 모듈: `network`, `security`, `rds-mysql`, `elasticache-valkey` | - |
| 이준이 | • 루트: `eks`, `ci`, `alert`<br>• 모듈: `eks` (공식 모듈), `admin-ec2`, `plan-ci-iam`, `alert` | • Terraform Plan CI 구축 |
| 진호용 | • 루트: `hybrid`<br>• 모듈: `hub-ec2`, `alb`, `cloudwatch-sns`, `s3`, `lambda` | • 온프레미스 구축 / 연결<br>• 허브 EC2 설정 |
| 최명수 | • 루트: `bootstrap`, `foundation`, `dns`<br>• 모듈: `ecr`, `acm`, `secrets-manager`, `failover-dns`, `nacl` | - |

---

## ⚙️ 루트별 구성 내용
 
1. **`bootstrap/`**
   * Terraform 상태(`tfstate`) 저장을 위한 S3 원격 백엔드를 생성합니다.
2. **`environments/prod/foundation/`**
   * 앱 이미지 저장을 위한 ECR 레포지토리를 생성합니다.
   * ALB용(서울, `ap-northeast-2`)과 CloudFront용(버지니아, `us-east-1`) ACM 인증서를 생성합니다.
   * 앱 비밀 값, Slack Webhook 저장을 위한 Secrets Manager 비밀을 생성합니다. (값은 콘솔에서 입력)
3. **`environments/prod/network/`**
   * VPC와 2개 AZ(2a, 2c)에 걸친 퍼블릭 / 프라이빗 / 격리 서브넷을 구성합니다.
   * NAT 게이트웨이를 2a 퍼블릭 서브넷에 하나만 두고, 두 AZ의 프라이빗 서브넷이 함께 사용합니다.
   * 기본 보안 그룹을 구성합니다.
   * Isolated 서브넷 NACL을 구성합니다.
4. **`environments/prod/data/`**
   * 온프레미스와 EKS가 함께 사용하는 RDS MySQL(Multi-AZ)과 ElastiCache Valkey(Multi-AZ)를 격리 서브넷에 구축합니다.
   * `modules/s3`로 Loki·Thanos 전용 버킷을 만듭니다. 최초 생성일(YYYYMMDD)을 로컬의 `observability_bucket_date`와 CI의 `PROD_OBSERVABILITY_BUCKET_DATE`에 같은 값으로 지정한 뒤 유지합니다. 버킷 이름·ARN·리전을 data 상태에 출력합니다.
5. **`environments/prod/eks/`**
   * EKS 클러스터와 관리형 노드 그룹(t3.medium, 최소 0 · 최대 4대)을 생성합니다.
   * Pod Identity 연결, Access Entry, Add-On, 클러스터 관리를 위한 `admin-ec2`를 함께 구성합니다.
   * `pod-identity.tf`가 data 상태의 버킷 ARN으로 Loki·Thanos용 IAM 역할 4개와 Pod Identity 연결을 관리합니다. 처음 도입할 때는 data 변경을 먼저 PR 검토·적용해 버킷 출력을 게시하고, 이어서 EKS 변경의 PR plan을 확인합니다.
   * **버전 고정**: 노드 AMI(`node_ami_release_version`)와 Add-On(`addon_versions`) 버전을 변수로 고정합니다. 고정하지 않으면 plan · apply 때마다 최신 버전을 조회해 의도하지 않은 노드 교체나 Add-On 업데이트가 끼어듭니다. `kubernetes_version`을 올릴 때 두 값도 같은 버전대로 함께 바꾸고, Manifest 저장소의 Karpenter EC2NodeClass AMI 별칭도 맞춰 바꿉니다.
   * **시스템 Pod AZ 분산**: coredns · metrics-server · EBS CSI 컨트롤러 Add-On에 AZ별 분산 설정(`configuration_values`)을 넣어, 인프라 시작 시 먼저 뜬 노드 한 대에 쌍 Pod가 몰리지 않게 합니다. Add-On 설정 변경은 새 Pod가 Ready가 되어야 끝나므로 **워커 노드가 실행 중일 때** 적용합니다.
   * **Karpenter** (`karpenter.tf`): 컨트롤러 IAM 역할과 Pod Identity 연결(`kube-system/karpenter`), Karpenter 노드 IAM 역할과 Access Entry, 중단 알림 SQS 큐와 EventBridge 규칙을 만듭니다. 컨트롤러 · NodePool · EC2NodeClass는 Manifest 저장소에서 Argo CD로 설치합니다. 출력 `karpenter`의 큐 이름과 노드 역할 이름을 Manifest 값에 그대로 사용합니다.
   * **팀원 접근** (`team_access.tf`): `eks_team_access` 변수로 viewer(`AmazonEKSViewPolicy`) · operator(`AmazonEKSEditPolicy`) IAM 역할과 Access Entry를 만듭니다. 두 역할 모두 지정한 네임스페이스 범위로만 권한을 받습니다. 역할을 맡을 수 있는 IAM 사용자 · 역할과 네임스페이스는 로컬 `terraform.tfvars`와 GitHub 변수 `PROD_EKS_TEAM_ACCESS`에 같은 값으로 둡니다.
6. **`environments/prod/hybrid/`**
   * **연결**: 온프레미스와 VPC를 잇는 WireGuard 허브 EC2(EIP)를 만들고, 터널 대역 경로와 보안 그룹 규칙을 구성합니다.
   * **트래픽 분산**: ALB, 온프레미스 / EKS 대상 그룹, 가중치 기반 Listener Rule을 Terraform으로 관리합니다. EKS Pod는 ALB Controller의 TargetGroupBinding으로 대상 그룹에 등록됩니다.
   * **자동 전환**: Slow · Down 판단용 CloudWatch Alarm, SNS Topic, ALB 가중치를 변경하는 Lambda 함수를 구성합니다.
   * 운영 앱의 빅매치 예약 PUT은 EKS로 전달합니다. EKS 앱은 Pod Identity로 기존 `switch-state` 테이블의 예약 항목을 갱신하고 시작·종료 일정을 등록합니다. 수동 Scheduler 이벤트도 Lambda에서 처리합니다.
   * 앱 빅매치 예약은 5분부터 처리합니다. 전환 Lambda를 먼저 갱신한 뒤 공유 DB에 앱의 Flyway V18을 적용하고 앱을 배포합니다.
   * 매니페스트는 `big_match_app_namespace`와 `big_match_app_service_account`에 같은 값을 사용합니다. 기본값은 각각 `pickoff`, `pickoff-app`입니다. `switch_state_table_name`은 앱의 `BIG_MATCH_ROUTING_TABLE`이고, Scheduler 그룹·역할·함수는 hybrid의 기존 출력에서 가져옵니다.
   * Lambda 상태 전이 시험은 `python3 modules/lambda/scripts/run_handler_ci.py --report /tmp/lambda-report.json`으로 실행합니다. 같은 저장소의 PR은 CI가 결과 표 댓글을 갱신하고, 워크플로 요약과 결과 파일에도 시험 내역을 남깁니다.
7. **`environments/prod/dns/`**
   * 점검 페이지용 S3 버킷, CloudFront 배포, Route 53 장애 조치 레코드(주: ALB / 보조: CloudFront)를 구성합니다.
8. **`environments/prod/alert/`**
   * foundation · data · hybrid 상태의 출력(Slack Secret, RDS 식별자, ALB · 대상 그룹, 전환 Lambda)을 읽어 운영 경보를 구성합니다.
   * 운영 경보는 SNS 토픽(`team02-prod-alert`) → 알림 Lambda(`team02-prod-alert`) → Slack으로 전달합니다. 트래픽 전환용 경보(`hybrid`)와 SNS 토픽 · Lambda를 분리합니다.
   * 알림 Lambda 자체가 실패하면 Slack으로 알릴 수 없으므로, 그 경보는 비상 SNS 토픽(`team02-prod-alert-emergency`)으로 보내 담당자 이메일(`emergency_emails`)로 받습니다.
   * EventBridge Scheduler가 30분마다 Heartbeat를 알림 토픽에 보내, 알림 경로가 살아 있는지 확인합니다.

   | 경보 (`team02-prod-alert-*`) | 조건 |
   | --- | --- |
   | `eks-unhealthy` | EKS 대상 그룹 `HealthyHostCount` < 1, 1분 단위 2회 연속 |
   | `onprem-target-5xx` · `eks-target-5xx` | 대상 그룹별 대상 5xx 비율 5% 이상, 2분 단위 1회 |
   | `elb-5xx` | ALB 자체 5xx 비율 5% 이상, 2분 단위 1회 |
   | `weight-lambda-errors` | 가중치 변경 Lambda `Errors` 1회 이상, 1분 단위 1회 |
   | `weight-lambda-throttles` | 가중치 변경 Lambda `Throttles` 1회 이상, 1분 단위 3회 중 2회 |
   | `notification-errors` | 알림 Lambda `Errors` 1회 이상, 1분 단위 1회 → 비상 이메일 |
   | `rds-free-storage` | RDS `FreeStorageSpace` < 4GiB, 5분 단위 3회 연속 |

   **CloudWatch 대시보드**

   [`modules/cloudwatch-dashboard`](modules/cloudwatch-dashboard/)로 운영 대시보드 `team02-prod-dashboard`를 생성합니다. `hybrid` 상태에서 ALB와 온프레미스·EKS 대상 그룹 정보를, `data` 상태에서 RDS 인스턴스 식별자를 가져옵니다. Valkey 복제 그룹의 멤버 ID는 AWS 데이터 소스로 조회합니다.

   | 대상 | 표시 지표 |
   | --- | --- |
   | ALB | 온프레미스·EKS 대상 그룹별 요청 수(`RequestCount` 합계) |
   | RDS MySQL | CPU 사용률, DB 연결 수, 여유 메모리, 읽기·쓰기 지연 |
   | ElastiCache Valkey | 복제 그룹 멤버별 엔진 CPU 사용률, 연결 수, 메모리 사용률, 키 퇴출 수, 복제 지연 |

   각 지표는 서울 리전(`ap-northeast-2`)의 데이터를 1분 단위 시계열로 표시합니다. `alert` 적용 후 CloudWatch 콘솔의 **대시보드**에서 `team02-prod-dashboard`를 열 수 있습니다. 저장소 루트에서 다음 명령으로 대시보드 이름을 확인합니다.

   ```bash
   terraform -chdir=environments/prod/alert output -raw dashboard_name
   ```

9. **`environments/shared/ci/`**
   * GitHub Actions에서 `terraform plan`을 안전하게 수행할 수 있도록 OIDC 기반 IAM 역할을 생성합니다.
---
 
## 🚀 인프라 적용 및 삭제 절차
 
루트 간 의존성(예: 네트워크가 있어야 EKS와 DB를 만들 수 있음)에 따라 **정해진 순서**로 `apply`와 `destroy`를 진행해야 합니다.
각 디렉터리에서 `terraform fmt` → `terraform init` → `terraform validate` → `terraform plan` → `terraform apply` 순서로 실행합니다.
 
### 1. 인프라 구축 순서 (Apply)
 
```bash
# 0. 원격 상태 백엔드 (최초 1회)
cd bootstrap
# 1. 공통 인프라
cd environments/prod/foundation
# 2. 네트워크
cd environments/prod/network
# 3. 데이터 저장소
cd environments/prod/data
# 4. EKS 클러스터
cd environments/prod/eks
# 5. 하이브리드 연결 및 트래픽 분산 (EKS 리소스를 참조하므로 eks 이후 적용)
cd environments/prod/hybrid
# 6. DNS 및 장애 조치 (hybrid에서 생성한 ALB를 참조하므로 hybrid 이후 적용)
cd environments/prod/dns
# 7. 운영 경보 및 대시보드 (foundation · data · hybrid 적용 후)
cd environments/prod/alert
```
 
> `environments/shared/ci/`는 다른 루트와 의존 관계가 없으므로 `bootstrap` 이후 필요할 때 적용합니다.
>
> `alert`를 처음 적용하면 비상 경보 수신 이메일마다 SNS 구독 확인 메일이 갑니다. 각 담당자가 메일의 확인 링크를 눌러야 비상 경보를 받습니다.
 
### 2. 인프라 정리 및 삭제 순서 (Destroy)
 
> ⚠️ **주의:** 생성의 역순으로 삭제합니다.
> `hybrid`를 내리기 전에 EKS의 TargetGroupBinding 등 Argo CD가 배포한 클러스터 내부 리소스를 먼저 정리해야 합니다.
> `eks`를 내리기 전에 Karpenter가 만든 EC2 · 인스턴스 프로파일 · 시작 템플릿을 먼저 정리해야 합니다. Terraform이 만든 리소스가 아니어서, 남아 있으면 서브넷 · 보안 그룹 삭제가 실패하거나 비용이 계속 나갑니다.
> 클러스터 내부 정리 절차는 Manifest 저장소 README의 **클러스터 정리 순서**를 따릅니다.
 
```bash
# 1. 운영 경보 및 대시보드 정리
cd environments/prod/alert
# 2. DNS 및 장애 조치 정리
cd environments/prod/dns
# 3. 하이브리드 연결 및 트래픽 분산 정리 (TargetGroupBinding 선행 삭제)
cd environments/prod/hybrid
# 4. EKS 클러스터 정리 (클러스터 내부 리소스 · Karpenter 노드 선행 삭제)
cd environments/prod/eks
# 5. 데이터 저장소 정리
cd environments/prod/data
# 6. 네트워크 정리
cd environments/prod/network
# 7. 공통 인프라 정리
cd environments/prod/foundation
```

---

## 🔁 일상 운영 - 인프라 시작 · 중지

비용을 줄이기 위해 작업하지 않는 시간에는 EKS 노드 · NAT · RDS · 관리용 EC2 · 허브 EC2를 내립니다. 스크립트는 `script/`에 있습니다.

| 스크립트 | 실행 위치 | 동작 |
| --- | --- | --- |
| `karpenter-ctl.sh {stop\|start\|status}` | 관리용 EC2 (`ssm-user`, sudo 없이) | `stop`: Karpenter 노드가 0대인지 확인한 뒤 컨트롤러를 0개로 줄임. 노드가 남아 있으면 아무것도 바꾸지 않고 멈춤<br>`start`: 관리형 노드가 Ready인지 확인한 뒤 컨트롤러를 2개로 늘림 |
| `stop-infra.sh` | 로컬, 저장소 루트 | EKS 관리형 노드 0대 → NAT 제거 → RDS · 관리용 EC2 · 허브 EC2 중지 |
| `start-infra.sh` | 로컬, 저장소 루트 | RDS 시작 → NAT 생성 → EKS 관리형 노드 4대 → 관리용 EC2 · 허브 EC2 시작 |
| `cleanup-runner.sh [--apply] [--clear-ci-caches]` | 관리용 EC2 (`sudo`) | Self-Hosted Runner의 디스크 정리. 옵션 없이 실행하면 삭제 후보만 보여 줌 |

**중지 순서**

```bash
# 1. 관리용 EC2 - Karpenter 컨트롤러 정지
#    Karpenter 노드가 남아 있으면 멈추고 대응 순서를 출력함 (부하 시험 직후라면 5분 뒤 다시 실행)
bash karpenter-ctl.sh stop
# 2. 로컬 - 저장소 루트에서 인프라 중지
./script/stop-infra.sh
```

**시작 순서**

```bash
# 1. 로컬 - 저장소 루트에서 인프라 시작
./script/start-infra.sh
# 2. 관리용 EC2 - 관리형 노드가 Ready가 된 뒤 Karpenter 컨트롤러 재개
bash karpenter-ctl.sh start
```

> - 컨트롤러가 꺼져 있는 동안 Karpenter 노드가 남아 있으면 정리할 주체가 없으므로, 반드시 노드가 0대인 상태에서 컨트롤러를 정지합니다.
> - Argo CD는 Karpenter Deployment의 `replicas`를 비교에서 제외하므로, 스크립트로 바꾼 컨트롤러 수가 되돌려지지 않습니다.
> - 관리용 EC2에는 스크립트를 `~/scripts`에 복사해 사용합니다. 저장소의 스크립트를 수정하면 관리용 EC2의 사본도 함께 갱신합니다.

---

## 🤖 CI (GitHub Actions)

GitHub 제공 러너의 조직 사용량이 소진되어, 이 저장소의 워크플로를 관리용 EC2에 설치한 **Self-Hosted Runner**(라벨 `[self-hosted, linux, team02]`)에서 실행합니다. 러너는 systemd 서비스로 등록되어 EC2가 시작되면 함께 실행됩니다. 인프라를 중지해 관리용 EC2가 꺼져 있는 동안에는 워크플로가 시작되지 않고 대기합니다.

| 워크플로 | 실행 조건 | 동작 |
| --- | --- | --- |
| `terraform-plan.yml` | `main`으로 가는 PR 중 `environments/prod/**` · `modules/**` 변경 | 바뀐 루트(foundation · network · data · eks · hybrid · dns · alert)만 OIDC 역할로 `terraform plan`을 실행하고 결과를 PR 댓글로 남김 |
| `lambda-handler-test.yml` | `modules/lambda/**` 변경 PR, 수동 실행 | 가중치 전환 Lambda 상태 전이 시험을 실행하고 결과 표를 PR 댓글 · 워크플로 요약에 남김 |

Terraform Plan CI는 로컬 `terraform.tfvars`에 두는 값을 GitHub 저장소 **변수(Variables)** 에서 읽습니다. 로컬 값을 바꾸면 같은 이름의 변수도 함께 바꿉니다.

| 변수 | 사용하는 루트 |
| --- | --- |
| `TEAM_NUMBER` · `STATE_BUCKET` · `PROD_VPC_CIDR` · `PROD_ONPREM_CIDRS` · `OWNER_ID` · `APP_REPO_ID` | 공통 |
| `PROD_<루트>_OWNER` | 각 루트의 `owner` |
| `PROD_DATA_MYSQL_DB_NAME` · `PROD_DATA_MYSQL_USERNAME` · `PROD_DATA_MYSQL_FINAL_SNAPSHOT_IDENTIFIER` · `PROD_OBSERVABILITY_BUCKET_DATE` | `data` |
| `PROD_EKS_TEAM_ACCESS` | `eks` (JSON 형식, `eks_team_access`) |
| `PROD_HYBRID_WIREGUARD_SOURCE_CIDRS` · `PROD_HYBRID_SERVICE_HOSTNAME` · `PROD_HYBRID_TUNNEL_CIDR` · `PROD_HYBRID_WORKER_TUNNEL_CIDRS` | `hybrid` |
| `PROD_ALERT_EMERGENCY_EMAILS` | `alert` (JSON 형식, `emergency_emails`) |

---

## 🏷️ 공통 리소스 태그 (Team Tags)

모든 인프라 자원은 추적과 관리를 위해 다음 공통 태그를 필수로 포함합니다.
* **`Team`**: `32`
* **`Project`**: `pickoff`
* **`Environment`**: `prod`
* **`Owner`**: `<student_id>`
* **`ManagedBy`**: `terraform`, `kubernetes`, `manual` 등
