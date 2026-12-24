# Pick-Off Manifests

스포츠 경기 승부 예측 서비스 **Pick-Off**의 Kubernetes 매니페스트 저장소입니다.

Pick-Off는 **온프레미스 Kubernetes 클러스터(주 환경)** 와 **AWS EKS(보조 환경)** 에서 같은 앱을 함께 운영하는 하이브리드 아키텍처입니다. 하나의 ALB가 평상시 요청을 70:30으로 나누고, 온프레미스에 지연이나 중단이 생기면 EKS로 트래픽을 옮깁니다. 두 환경의 앱은 AWS의 같은 RDS MySQL과 ElastiCache Valkey를 사용합니다.

이 저장소는 두 클러스터에 설치된 각 Argo CD가 바라보는 **단일 GitOps 저장소**입니다. 공통 매니페스트는 한 곳에서 관리하고, 환경마다 다른 부분만 Kustomize overlay로 분리합니다.

---

## 디렉터리 구조

```
project3-team02-pickoff-manifests/
├── apps/pickoff/                                  # Pick-Off 앱 매니페스트 (Kustomize)
│   ├── base/                                      # 모든 환경 공통 - 쿠버네티스 기본 리소스만 사용
│   │   ├── kustomization.yaml                     # 이미지 태그 · APP_VERSION (앱 저장소 CD가 수정)
│   │   ├── deployment.yaml                        # 앱 Deployment - replicas 2, 프로브, 종료 대기
│   │   ├── service.yaml                           # http(80 → 8080) · management(8081)
│   │   ├── serviceaccount.yaml                    # pickoff-app - K8s API 토큰 마운트 안 함
│   │   ├── configmap.yaml                         # AWS와 무관한 공통 앱 설정
│   │   ├── pdb.yaml                               # PodDisruptionBudget - 동시에 내려가는 Pod 1개로 제한
│   │   └── dashboards/                            # 앱 지표 Grafana 대시보드 (ConfigMap, 두 overlay가 불러옴)
│   ├── components/aws-data/                       # AWS 리소스 연결 공통 (Kustomize Component)
│   │   ├── kustomization.yaml                     # Component 리소스 · 패치 구성
│   │   ├── configmap.yaml                         # RDS · Valkey 엔드포인트
│   │   ├── externalsecret-db.yaml                 # RDS 관리형 Secret → DB 계정
│   │   ├── externalsecret-app.yaml                # 앱 비밀 값 (OAuth · 내부 토큰 등)
│   │   └── deployment-patch.yaml                  # envFrom 추가 · Reloader 어노테이션
│   └── overlays/
│       ├── eks/                                   # EKS 전용
│       │   ├── kustomization.yaml                 # 리소스 · 패치 구성, 마이그레이션 Job 이미지 전달
│       │   ├── deployment-eks.yaml                # replicas 제거(HPA 관리) · APP_SITE · AZ 분산 배치 · Sync Wave
│       │   ├── configmap-eks.yaml                 # 빅 매치 예약(EventBridge Scheduler) 설정
│       │   ├── migrate-job.yaml                   # DB 마이그레이션 Job (Sync Hook)
│       │   ├── hpa.yaml                           # Pod 2 ~ 8개 (CPU 60%)
│       │   ├── targetgroupbinding.yaml            # EKS 대상 그룹에 Pod IP 등록
│       │   ├── servicemonitor.yaml                # Actuator 메트릭 수집
│       │   ├── external-secrets-podmonitor.yaml   # ESO 컨트롤러 메트릭 수집 (DB Secret 동기화 경보용)
│       │   ├── prometheusrule.yaml                # 앱 경보 · 기록 규칙
│       │   ├── alertmanagerconfig.yaml            # 경보 → Slack ([EKS])
│       │   └── externalsecret-slack.yaml          # Slack 경보 Webhook URL
│       └── onprem/                                # 온프레미스 전용
│           ├── kustomization.yaml                 # 리소스 · 패치 구성
│           ├── deployment-onprem.yaml             # APP_SITE · imagePullSecrets · 노드 분산 배치 · 종료 허용 60초
│           ├── service-onprem.yaml                # NodePort 30080 (8080만 노출)
│           ├── ecr-authorization-token.yaml       # ECR 인증 토큰 생성기 (ESO Generator)
│           ├── externalsecret-ecr.yaml            # 이미지 Pull Secret (1시간마다 토큰 갱신)
│           ├── servicemonitor.yaml                # Actuator 메트릭 수집
│           ├── external-secrets-podmonitor.yaml   # ESO 컨트롤러 메트릭 수집 (DB Secret 동기화 경보용)
│           ├── prometheusrule.yaml                # 앱 경보 · 기록 규칙 (EKS와 같은 내용)
│           ├── alertmanagerconfig.yaml            # 경보 → Slack ([ONPREM])
│           └── externalsecret-slack.yaml          # Slack 경보 Webhook URL
│
├── clusters/                                      # Argo CD Application (App of Apps)
│   ├── argocd-cm-patch.yaml                       # Application Health 평가 - 설치 직후 수동 적용
│   ├── eks/
│   │   ├── root.yaml                              # 루트 Application - 최초 1회 kubectl apply
│   │   └── apps/                                  # 자식 Application
│   │       ├── alb-controller.yaml                # Wave 0 · AWS Load Balancer Controller
│   │       ├── external-secrets.yaml              # Wave 1 · External Secrets Operator
│   │       ├── reloader.yaml                      # Wave 1 · Reloader
│   │       ├── karpenter.yaml                     # Wave 1 · Karpenter 컨트롤러 (노드 자동 확장)
│   │       ├── platform-eks.yaml                  # Wave 2 · platform/eks/resources
│   │       ├── thanos-objstore.yaml               # Wave 2 · Prometheus Sidecar의 저장소 설정
│   │       ├── kube-prometheus-stack.yaml         # Wave 3 · Prometheus · Alertmanager · Grafana
│   │       ├── loki.yaml                          # Wave 3 · 로그 저장 및 조회
│   │       ├── pickoff.yaml                       # Wave 4 · apps/pickoff/overlays/eks
│   │       ├── alloy.yaml                         # Wave 5 · EC2 워커별 로그 수집
│   │       └── thanos.yaml                        # Wave 6 · Thanos 조회 및 저장소 관리
│   └── onprem/
│       ├── root.yaml                              # 루트 Application - 최초 1회 kubectl apply
│       └── apps/                                  # 자식 Application
│           ├── external-secrets.yaml              # Wave 1 · External Secrets Operator
│           ├── reloader.yaml                      # Wave 1 · Reloader
│           ├── platform-onprem.yaml               # Wave 2 · platform/onprem/resources
│           ├── thanos.yaml                        # Wave 2 · 지표 저장 설정과 조회 서비스
│           ├── kube-prometheus-stack.yaml         # Wave 3 · Prometheus · Alertmanager · Grafana
│           ├── loki.yaml                          # Wave 3 · 로그 저장 및 조회
│           ├── pickoff.yaml                       # Wave 4 · apps/pickoff/overlays/onprem
│           └── alloy.yaml                         # Wave 5 · VM 워커별 로그 수집
│
└── platform/                                      # 클러스터 단위 설정 - 앱 배포 전에 갖춰야 하는 기반 구성
    ├── common/
    │   ├── values/                                # Loki · Alloy · Prometheus/Thanos · Grafana 공통 Helm 값
    │   └── dashboards/                            # 로그 Grafana 대시보드 (kube-prometheus-stack Application이 함께 배포)
    ├── thanos/                                    # Query · Store Gateway · Compactor의 base와 환경별 overlays
    ├── eks/
    │   ├── values/                                # Helm 차트 values
    │   │   ├── alb-controller-values.yaml         # 클러스터 · VPC, 기본 태그, 2개 AZ별 분산
    │   │   ├── karpenter-values.yaml              # 클러스터 이름 · 중단 알림 큐, 컨트롤러 2개
    │   │   ├── loki-values.yaml                   # S3 · Pod Identity · gp3-loki
    │   │   ├── thanos-sidecar-values.yaml         # Sidecar의 오브젝트 설정 마운트
    │   │   └── kube-prometheus-stack-values.yaml  # gp3 PVC 10Gi, 7일 보관
    │   └── resources/                             # 클러스터 범위 리소스
    │       ├── cluster-secret-store.yaml          # Secrets Manager 연결 - Pod Identity 인증
    │       ├── karpenter-nodepool.yaml            # Karpenter 노드 범위 (t3.medium · 온디맨드 · vCPU 합계 4) · 정리 규칙
    │       ├── karpenter-ec2nodeclass.yaml        # Karpenter 노드 IAM 역할 · AMI 고정 · 서브넷 · SG · 디스크 · 태그
    │       ├── storageclass-gp3-loki.yaml         # Loki WAL 전용 Retain 클래스
    │       └── storageclass-gp3.yaml              # 기본 StorageClass (EBS gp3)
    └── onprem/
        ├── values/                                # Helm 차트 values
        │   ├── loki-values.yaml                   # SeaweedFS · k8s-worker2
        │   ├── thanos-sidecar-values.yaml         # Sidecar의 오브젝트 설정 · CA · 키 참조
        │   └── kube-prometheus-stack-values.yaml  # 로컬 PV 10Gi, 7일 보관
        └── resources/                             # 클러스터 범위 리소스
            ├── cluster-secret-store.yaml          # Secrets Manager 연결 - 액세스 키 인증
            ├── loki-local-storage.yaml            # Loki 로컬 PV (k8s-worker2)
            └── prometheus-local-storage.yaml      # Prometheus 로컬 PV (k8s-worker1)
```

| 위치 | 기준 |
| --- | --- |
| `base/` | 두 환경에서 내용이 같고, 쿠버네티스 기본 리소스만으로 구성되는 리소스 |
| `components/aws-data/` | AWS 리소스(RDS · Valkey · Secrets Manager) 연결 정보. 두 overlay가 함께 불러옴 |
| `overlays/<env>/` | 한 환경에서만 쓰거나 환경마다 값이 다른 리소스 (모니터링 리소스 포함) |
| `clusters/<env>/apps/` | 루트 Application이 동기화하는 자식 Application |
| `platform/<env>/values/` | 플랫폼 도구 Helm 차트 설정. Argo CD가 K8s 리소스로 적용하지 않도록 `resources/`와 분리 |
| `platform/<env>/resources/` | ClusterSecretStore, StorageClass, PersistentVolume처럼 클러스터 전체가 쓰는 리소스 |

---

## 앱 배포 흐름

```
App 저장소 변경
  → GitHub Actions: 이미지 빌드 → ECR 푸시
  → GitHub Actions: 이 저장소의 apps/pickoff/base/kustomization.yaml 이미지 태그 · APP_VERSION 변경 커밋
  → 두 클러스터의 Argo CD가 변경 감지 (기본 3분 주기)
  → EKS: DB 마이그레이션 Job 실행 → 성공 후 롤링 업데이트
  → 온프레미스: 롤링 업데이트
```

- 이미지 태그는 `base/`에 한 번만 적혀 있어, 커밋 하나로 두 환경이 같은 버전을 배포합니다.
- DB 마이그레이션 Job은 같은 RDS에 두 번 실행되지 않도록 **EKS에서만** 실행합니다.
- 두 클러스터의 Argo CD가 각자 변경을 감지하므로, 배포 중에는 두 환경이 서로 다른 버전으로 응답하는 시간이 생깁니다.
- 두 버전이 동시에 응답하면 안 되는 변경(DB 스키마 변경, API 요청 · 응답 형식 변경 등)은 서비스 점검 시간에 배포합니다.

---

## 리소스 배포 흐름

각 클러스터에서 Argo CD를 설치한 뒤 루트 Application을 한 번만 등록하면, 나머지는 Argo CD가 `clusters/<env>/apps/`를 읽어 순서대로 동기화합니다.

### 사전 준비 (온프레미스)

Git에 두지 않는 인증 정보와 로컬 저장 공간을 루트 등록 전에 준비합니다.

```bash
# 1. ESO용 액세스 키 (Secrets Manager 읽기 전용) → ClusterSecretStore가 참조
kubectl create namespace external-secrets
read -rsp "ESO Access Key ID: " AKID; echo; read -rsp "ESO Secret Access Key: " SAK; echo
kubectl -n external-secrets create secret generic aws-eso-credentials \
  --from-literal=access-key-id="$AKID" --from-literal=secret-access-key="$SAK"

# 2. ECR용 액세스 키 (이미지 Pull 전용) → ECRAuthorizationToken이 참조
kubectl create namespace pickoff
read -rsp "ECR Access Key ID: " AKID; echo; read -rsp "ECR Secret Access Key: " SAK; echo
kubectl -n pickoff create secret generic aws-ecr-credentials \
  --from-literal=AWS_ACCESS_KEY_ID="$AKID" --from-literal=AWS_SECRET_ACCESS_KEY="$SAK"
unset AKID SAK

# 3. Prometheus 로컬 PV 디렉터리 (k8s-worker1에서 실행, 디스크 여유 10Gi 이상)
sudo mkdir -p /var/lib/pickoff/prometheus
sudo chown -R 1000:2000 /var/lib/pickoff/prometheus
```

### 관측 스택 배포 준비

온프레미스는 `k8s-control`에 5GiB, 두 워커에 각각 4GiB를 할당한다. `k8s-worker2`에 Loki용 10Gi 이상을 확보하고 디스크를 `/var/lib/loki`에 마운트한다. 아래 명령으로 마운트와 용량을 확인한 뒤 마운트 지점의 소유자를 Loki 실행 계정(`10001:10001`)으로 설정한다. 각 배치 후보 워커에는 Thanos의 작업 디스크(Store Gateway 2Gi, Compactor 8Gi)를 수용할 여유도 필요하다.

```bash
# k8s-worker2
findmnt --mountpoint /var/lib/loki && df -h /var/lib/loki && sudo chown 10001:10001 /var/lib/loki
```

Ubuntu 호스트의 SeaweedFS는 워커에서 `https://192.168.56.1:8333`로 접근할 수 있어야 한다. 버킷 `<s3_bucket>`에 Loki용 `logs/`와 Thanos용 `metrics/` 접근 키를 각각 발급하고, 서버 인증서에는 IP SAN `192.168.56.1`을 넣는다. 다음 예시는 운영자 홈에 준비한 CA와 두 파일을 사용한다. 각 `.env` 파일에는 해당 키의 `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`를 한 줄씩 넣는다.

```bash
# 온프레미스 kubectl 컨텍스트, 최초 설치 시 실행
kubectl create namespace monitoring --dry-run=client -o yaml | kubectl apply -f -
kubectl -n monitoring create configmap seaweedfs-ca --from-file=ca.crt="$HOME/.config/pickoff/seaweedfs-ca.crt"
kubectl -n monitoring create secret generic seaweedfs-loki --from-env-file="$HOME/.config/pickoff/seaweedfs-loki.env"
kubectl -n monitoring create secret generic seaweedfs-thanos --from-env-file="$HOME/.config/pickoff/seaweedfs-thanos.env"
```

키나 CA를 교체할 때는 해당 Secret·ConfigMap을 갱신하고 이를 읽는 Loki, Prometheus Sidecar, Store Gateway 또는 Compactor의 Pod를 순서대로 재시작한다.

EKS는 인프라 `data` 루트의 `observability_bucket_name`·`observability_bucket_region` 출력이 매니페스트의 `<s3_bucket>`·`ap-northeast-2`와 일치하는지 확인한다. `eks` 루트와 Pod Identity Agent를 적용해 `monitoring`의 `loki`, `kube-prometheus-stack-prometheus`, `thanos-store-gateway`, `thanos-compactor`를 각 역할에 연결한다. 두 환경 모두 클라이언트 자격으로 자기 접두사의 목록·읽기와 역할별 쓰기를 검증한다. 첫 업로드나 Loki 초기화에서 아직 없는 키를 읽을 때 `404`가 와야 한다. `403`이면 버킷 권한을 확인한다.

### Argo CD 설치 · 루트 등록

```bash
# 1. Argo CD 설치 (CRD 크기 때문에 서버 측 적용)
kubectl create namespace argocd
kubectl apply -n argocd --server-side --force-conflicts \
  -f https://raw.githubusercontent.com/argoproj/argo-cd/v3.5.6/manifests/install.yaml

# 2. Application Health 평가 설정 (Sync Wave가 이전 단계 완료를 기다리도록) - 루트 등록 전에 반드시 적용
kubectl -n argocd patch configmap argocd-cm --type merge --patch-file clusters/argocd-cm-patch.yaml
kubectl -n argocd get configmap argocd-cm -o yaml | grep -A13 'argoproj.io_Application'

# 3. 저장소 등록 (GitHub 저장소에 읽기 전용 Deploy Key 등록 후, 클러스터마다 별도 키 사용)
kubectl -n argocd create secret generic pickoff-manifests-repo \
  --from-literal=type=git \
  --from-literal=url=git@github.com:<github_org>/project3-team02-pickoff-manifests.git \
  --from-file=sshPrivateKey=<Deploy Key 개인 키 경로>
kubectl -n argocd label secret pickoff-manifests-repo argocd.argoproj.io/secret-type=repository

# 4. 루트 Application 등록
kubectl apply -f clusters/eks/root.yaml      # EKS
kubectl apply -f clusters/onprem/root.yaml   # 온프레미스
```

### Sync Wave

| Sync Wave | 관리 리소스 (Application 이름) | 먼저 배포하는 이유 |
| --- | --- | --- |
| 0 | AWS Load Balancer Controller (`aws-load-balancer-controller`) | Service 생성 시 호출되는 Webhook을 등록하므로, 다른 차트가 Service를 만들기 전에 준비 (EKS만) |
| 1 | External Secrets Operator (`external-secrets`) | 이후 리소스가 쓰는 ExternalSecret · ClusterSecretStore · Generator CRD 제공 |
| 1 | Reloader (`reloader`) | 앱보다 먼저 설치되어 Secret 변경 감지 |
| 1 | Karpenter (`karpenter`) | 이후 리소스가 쓰는 NodePool · EC2NodeClass CRD 제공 (EKS만) |
| 2 | ClusterSecretStore · Prometheus 및 Loki 볼륨 기반 · Karpenter NodePool · EC2NodeClass (`platform-<env>`) | 온프레미스 PV와 환경별 StorageClass 준비, EKS 노드 자동 확장 범위 지정 |
| 2 | EKS 저장소 설정 (`thanos-objstore`) | Prometheus Sidecar가 마운트할 ConfigMap 준비 |
| 2 | 온프레미스 Thanos (`thanos`) | 저장소 설정과 Query · Store Gateway · Compactor 준비 |
| 3 | `kube-prometheus-stack` · `loki` | 기존 Prometheus에 Sidecar 연결, Grafana 데이터소스와 앱 모니터링 CRD 제공 |
| 4 | Pick-Off 앱 (`pickoff`) | 위 CRD와 Secret 저장소가 모두 준비된 뒤 배포 |
| 5 | 워커별 Alloy (`alloy`) | `pickoff` 네임스페이스에 Pod 로그 조회용 Role·RoleBinding 생성 |
| 6 | EKS Thanos (`thanos`) | Alloy Pod가 먼저 배치된 워커에서 Query · Store Gateway · Compactor 실행 |

> - Argo CD는 기본 설정에서 Application 리소스의 Health를 평가하지 않아, Sync Wave가 이전 단계의 완료를 기다리지 않습니다. 루트 등록 전에 `clusters/argocd-cm-patch.yaml`을 적용합니다.
> - 모든 자식 Application에는 재시도(최대 5회, 10초부터 2배씩 최대 3분 간격)가 설정되어 있어, Webhook · CRD 준비 전에 발생한 일시적 실패는 자동으로 복구됩니다.

### 클러스터 정리 순서

두 클러스터 모두 **0 → 1 → 2 → 3 → 4 → 5 → 6** 순서로 진행합니다. 대상이 `EKS`인 단계는 EKS에서만 수행합니다.

| 단계 | 대상 | 작업 |
| --- | --- | --- |
| 0 | 공통 | 서비스 중이라면 ALB 가중치를 **정리하지 않는 쪽 환경**으로 모두 옮김 |
| 1 | 공통 | 루트 Application 자동 동기화 해제 |
| 2 | EKS | Pick-Off를 먼저 삭제하고 TargetGroupBinding 정리 확인 |
| 3 | EKS | Karpenter 컨트롤러가 남아 있을 때 NodePool · EC2NodeClass를 삭제하고 Karpenter 노드 정리 확인 |
| 4 | 공통 | 루트 Application 삭제 |
| 5 | 공통 | Argo CD가 지우지 않는 리소스(PVC · PV · 네임스페이스) 정리 |
| 6 | 공통 | (클러스터를 삭제하는 경우) Argo CD 삭제 |

**EKS에서 Pick-Off를 먼저 정리하는 이유:** TargetGroupBinding은 삭제될 때 ALB Controller가 대상 해제와 보안 그룹 규칙 정리를 마쳐야 사라집니다. 루트를 바로 삭제하면 정리 순서가 보장되지 않아 ALB Controller가 먼저 삭제될 수 있습니다. 온프레미스에는 ALB Controller와 TargetGroupBinding이 없으므로 2단계를 생략합니다.

**EKS에서 Karpenter 리소스를 루트보다 먼저 정리하는 이유:** NodePool을 지우면 Karpenter 컨트롤러가 자신이 만든 노드(NodeClaim)의 EC2를 종료하고, EC2NodeClass를 지우면 인스턴스 프로파일을 정리합니다. 루트를 바로 삭제해 컨트롤러가 먼저 사라지면 이 정리를 할 주체가 없어, EC2가 남거나 리소스 삭제가 finalizer에서 멈춥니다. 온프레미스에는 Karpenter가 없으므로 3단계를 생략합니다.

```bash
# 0. (공통) 서비스 중이라면 ALB 가중치를 정리하지 않는 쪽 환경으로 모두 옮긴 뒤 진행

# 1. (공통) 루트 Application의 자동 동기화 해제 (삭제한 자식 Application이 다시 생성되지 않도록)
kubectl -n argocd patch application root --type json \
  -p '[{"op":"remove","path":"/spec/syncPolicy/automated"}]'

# 2. (EKS) Pick-Off Application 삭제 → TargetGroupBinding이 사라지고 대상 그룹 대상이 해제될 때까지 대기
kubectl -n argocd delete application pickoff
kubectl -n pickoff get targetgroupbinding                                   # 결과 없음
aws elbv2 describe-target-health --target-group-arn <EKS 대상 그룹 ARN>       # 등록된 대상 없음

# 3. (EKS) Karpenter 노드 정리 - 노드 종료는 컨트롤러가 하므로 컨트롤러가 실행 중인지 먼저 확인
kubectl -n kube-system get deploy karpenter                                 # READY 1 이상
#    READY가 0이면(인프라 중지 때 컨트롤러를 0개로 줄여 둔 경우) 2개로 늘리고 준비될 때까지 대기
#    컨트롤러는 관리형 노드에만 배치되므로 관리형 노드가 Ready인 상태에서 실행
kubectl -n kube-system scale deploy karpenter --replicas=2
kubectl -n kube-system rollout status deploy/karpenter --timeout=180s
#    platform-eks가 NodePool을 다시 만들지 않도록 자동 동기화 해제
kubectl -n argocd patch application platform-eks --type json \
  -p '[{"op":"remove","path":"/spec/syncPolicy/automated"}]'
kubectl delete nodepool default                                             # Karpenter 노드 종료까지 대기
kubectl get nodeclaims                                                      # 결과 없음
kubectl delete ec2nodeclass default                                         # 인스턴스 프로파일 정리까지 대기
aws ec2 describe-instances --filters Name=tag:ManagedBy,Values=karpenter \
  Name=instance-state-name,Values=pending,running,stopping,stopped \
  --query 'Reservations[].Instances[].InstanceId'                           # 결과 없음
aws iam list-instance-profiles-for-role --role-name team02-prod-karpenter-node-role \
  --query 'InstanceProfiles[].InstanceProfileName'                          # 결과 없음

# 4. (공통) 루트 Application 삭제 (남은 자식 Application과 리소스 정리)
kubectl -n argocd delete application root
kubectl -n argocd get applications                                           # 결과 없음

# 5. (공통) Argo CD가 지우지 않는 리소스 정리
#  - Prometheus와 Loki의 StatefulSet이 만든 PVC는 남음
kubectl get pvc -A
kubectl get pv -o wide
#  - monitoring까지 철거할 때는 먼저 각 PVC의 PV 이름과 EKS volumeHandle을 기록한다.
#    네임스페이스 삭제 시 EKS Prometheus의 gp3 EBS는 Delete, Loki의 gp3-loki EBS는 Retain이다.
#    온프레미스 로컬 데이터는 각 워커 디스크에 남는다. 재설치 시 기존 볼륨을 다시 연결한다.
kubectl delete namespace pickoff external-secrets reloader
#    모니터링 PVC와 수동 생성 Secret까지 폐기할 때만 실행
# kubectl delete namespace monitoring

#    (EKS) 남은 AWS 리소스 확인
#    - Project=pickoff EBS 볼륨에서 보존한 Loki volumeHandle과 철거 대상을 구분
#    - EKS 노드 보안 그룹: ALB 허용 규칙(TCP 8080)이 남아 있지 않은지
#    - Karpenter가 만든 시작 템플릿: 남아 있으면 삭제
aws ec2 describe-launch-templates --filters Name=tag:ManagedBy,Values=karpenter \
  --query 'LaunchTemplates[].LaunchTemplateName'

# 6. (공통 · 클러스터를 삭제하는 경우) Argo CD 삭제
kubectl delete -n argocd -f https://raw.githubusercontent.com/argoproj/argo-cd/v3.5.6/manifests/install.yaml
kubectl delete namespace argocd
#    EKS는 이후 Terraform으로 인프라 정리
```

> (EKS) TargetGroupBinding이 삭제 중 상태로 멈추면 ALB Controller가 하던 정리를 직접 수행합니다.
> 1. EKS 대상 그룹에 남은 Pod IP 대상을 등록 해제합니다. (`aws elbv2 describe-target-health`로 확인 후 `aws elbv2 deregister-targets`)
> 2. EKS 노드 보안 그룹에 남은 ALB 허용 규칙(TCP 8080)을 삭제합니다.
> 3. TargetGroupBinding의 finalizer를 제거합니다. (`kubectl -n pickoff patch targetgroupbinding pickoff-app --type merge -p '{"metadata":{"finalizers":null}}'`)

---

## 환경별 주요 설정

| 항목 | 온프레미스 | EKS | 정의 위치 |
| --- | --- | --- | --- |
| 앱 네임스페이스 | `pickoff` | `pickoff` | `clusters/<env>/apps/` |
| 앱 ServiceAccount | `pickoff-app` | `pickoff-app` | `base/` |
| 외부 노출 | NodePort `30080` | TargetGroupBinding (IP 대상) | `overlays/<env>/` |
| 앱 Pod 수 | 2개 (HPA 미사용) | HPA 2 ~ 8개 (CPU 60%) | `base/` · `overlays/eks/` |
| Pod 분산 배치 | 워커 노드별 1개 (필수) | AZ별 균등 (필수) · 같은 AZ 안에서는 다른 노드 (선호) | `overlays/<env>/deployment-<env>.yaml` |
| 동시 중단 제한 | PDB `maxUnavailable: 1` | PDB `maxUnavailable: 1` | `base/pdb.yaml` |
| 종료 허용 시간 | 60초 (preStop 15초 포함) | 45초 (preStop 15초 포함) | `base/` · `overlays/onprem/` |
| 롤링 업데이트 진행 기준 | Readiness Probe | Readiness Probe + ALB 대상 그룹 healthy (Pod Readiness Gate) | `clusters/eks/apps/pickoff.yaml` |
| 노드 자동 확장 | 없음 (워커 2대 고정) | Karpenter (t3.medium 온디맨드, vCPU 합계 4 이하) | `platform/eks/` |
| 이미지 저장소 · 태그 | ECR `team02/pickoff` | ECR `team02/pickoff` | `base/kustomization.yaml` |
| 이미지 받기 | ECR 토큰 Secret (ESO Generator로 갱신) | 워커 노드 IAM 역할 | `overlays/onprem/` |
| 빅 매치 예약 | 없음 (ALB 경로 규칙으로 EKS에 전달) | EventBridge Scheduler 호출 | `overlays/eks/configmap-eks.yaml` |
| 앱 AWS 자격 증명 | 없음 | Pod Identity | Terraform |
| DB 마이그레이션 | 없음 | Sync Hook Job | `overlays/eks/migrate-job.yaml` |
| RDS 접속 | `3306`, WireGuard 터널 경유 | `3306`, VPC 내부 | `components/aws-data/` |
| Valkey 접속 | `6379`, TLS | `6379`, TLS | `components/aws-data/` |
| DB 자격 증명 | RDS 관리형 Secret → ESO | RDS 관리형 Secret → ESO | `components/aws-data/` |
| 앱 비밀 값 | `team02/prod/pickoff-app` → ESO | `team02/prod/pickoff-app` → ESO | `components/aws-data/` |
| ClusterSecretStore 인증 | 액세스 키 | Pod Identity | `platform/<env>/resources/` |
| Secret 변경 반영 | Reloader (annotations 전략) | Reloader (annotations 전략) | `components/aws-data/` |
| Prometheus TSDB | `k8s-worker1` 로컬 PV 10Gi | 기존 gp3 PVC 10Gi | `platform/<env>/values/` · 7일 또는 8GB |
| Loki WAL · 삭제 마커 | `k8s-worker2:/var/lib/loki` 로컬 PV 10Gi | `gp3-loki` PVC 10Gi, 첫 배치 `ap-northeast-2a` 선호 | `platform/<env>/` |
| 오브젝트 저장 | Ubuntu SeaweedFS | AWS S3 | 같은 환경의 `logs/`와 `metrics/` 모두 14일 |
| 경보 전달 | Slack (`[ONPREM]` 제목) | Slack (`[EKS]` 제목) | `overlays/<env>/` |

---

## 로그와 지표 확인

각 워커의 Alloy는 자기 노드에서 실행 중인 `pickoff-app`의 `app` 컨테이너와 호스트 journal의 kubelet·containerd·커널 로그를 같은 환경의 Loki로 전송한다. 호스트의 `/var/lib/alloy`에는 journal 커서와 전송 WAL이 남는다. `max_segment_age = "1h"`는 세그먼트 정리 기준이다. Loki가 사용하는 10Gi PVC에는 수신 WAL과 Compactor의 작업 파일이 남는다.

Grafana Explore에서 Loki 데이터소스로 `{source="app", namespace="pickoff"}`, `{source="journal", unit="kubelet.service"}`, `{source="journal", unit="containerd.service"}`, `{source="journal", transport="kernel"}`을 조회한다. 워커 로그의 `node` 라벨을 실제 워커 목록과 대조한다. 두 클러스터의 Grafana 기본 Prometheus 데이터소스는 기존 UID `prometheus`로 Thanos Query를 호출한다. Query의 Stores 화면에서 Prometheus Sidecar와 Store Gateway 연결을 확인한다.

Sidecar는 신규 2시간 블록을 `metrics/`로 올린다. 기존에 압축된 블록은 로컬 보관 기간 동안 Sidecar에서 조회한다. 첫 업로드 후 Store Gateway가 동기화한 블록 시간대의 지표와 Loki가 플러시한 시간대의 로그를 조회하고, 각 오브젝트 저장소의 읽기 기록과 대조한다.

### 대시보드

| 대시보드 | ConfigMap (네임스페이스) | 정의 위치 |
| --- | --- | --- |
| 앱 API 지표 | `pickoff-api-dashboard` (`pickoff`) | `apps/pickoff/base/dashboards/` - 두 overlay가 리소스로 불러옴 |
| 앱 로그 | `pickoff-logs-dashboard` (`monitoring`) | `platform/common/dashboards/` - `kube-prometheus-stack` Application이 함께 배포 |

두 ConfigMap 모두 Grafana 사이드카가 대시보드를 찾는 `grafana_dashboard: "1"` 라벨을 붙여 배포합니다.

### 앱 경보 규칙

`overlays/<env>/prometheusrule.yaml`에 두 환경이 같은 규칙을 둡니다. `team: pickoff` 라벨이 붙은 경보만 `alertmanagerconfig.yaml`이 Slack으로 보내며, 제목 앞의 `[EKS]` · `[ONPREM]`으로 환경을 구분합니다. 쿠버네티스 공통 경보(Pod 재시작 반복 · HPA 상한 도달 등)는 kube-prometheus-stack 기본 규칙이 제공하므로 따로 작성하지 않습니다.

| 경보 | 조건 | 지속 | 심각도 |
| --- | --- | --- | --- |
| `PickoffTargetAbsent` | 앱 메트릭 수집 대상이 없거나 수집 실패 (`up == 0` 또는 `absent`) | 3분 | critical |
| `PickoffAvailableReplicasLow` | 사용 가능한 Pod 수 < Deployment 목표 Pod 수 | 10분 | warning |
| `PickoffDatabaseSecretNotReady` | `pickoff-app-db` ExternalSecret의 Ready=False | 5분 | warning |

| 기록 규칙 | 내용 |
| --- | --- |
| `pickoff_app:latency_p95:rate5m` | 5분 기준 요청 응답 시간 p95 (`/actuator` · `/readyz` 제외) |
| `pickoff_app:error_ratio:rate5m` | 5분 기준 5xx 응답 비율 (5xx가 없으면 0) |

- `PickoffDatabaseSecretNotReady`는 ESO 컨트롤러 메트릭(`externalsecret_status_condition`)을 사용합니다. `external-secrets-podmonitor.yaml`이 `external-secrets` 네임스페이스의 ESO Pod를 수집 대상으로 추가합니다.
- Alertmanager는 같은 경보 이름을 묶어 30초 기다린 뒤 보내고, 해제될 때도 알림을 보내며, 계속 울리는 경보는 1시간마다 다시 알립니다.
- Prometheus Operator의 Admission Webhook을 꺼 두었기 때문에 규칙 문법 오류가 적용 시점에 막히지 않습니다. 규칙을 수정한 뒤 Prometheus 화면의 Rules에서 로드되었는지 확인합니다.

## 로컬 검증 명령어

```bash
# Kustomize 버전 확인 (Component 사용에 kustomize v3.7.0 이상 필요)
kubectl version --client

# 환경별 최종 매니페스트 렌더링
kubectl kustomize apps/pickoff/overlays/eks
kubectl kustomize apps/pickoff/overlays/onprem
kubectl kustomize platform/thanos/overlays/eks/objstore
kubectl kustomize platform/thanos/overlays/eks
kubectl kustomize platform/thanos/overlays/onprem

# 예시: 온프레미스 Loki. Application과 같은 순서로 공통 값과 환경 값을 전달한다.
helm template loki loki --repo https://grafana-community.github.io/helm-charts --version 22.1.1 \
  --namespace monitoring -f platform/common/values/loki-values.yaml -f platform/onprem/values/loki-values.yaml

# 클러스터 접근이 가능할 때 - CRD가 설치된 뒤 스키마까지 검증
kubectl apply -k apps/pickoff/overlays/eks --dry-run=server

# 클러스터 현재 상태와 차이 확인
kubectl diff -k apps/pickoff/overlays/eks
```