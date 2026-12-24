# Pick-Off

스포츠 승부 예측 서비스 Pick-Off를 온프레미스 Kubernetes(주 환경)와 AWS EKS(보조 환경)에 함께 올리고, 장애나 예상 피크에 맞춰 ALB 가중치를 자동으로 바꿔 예측 마감 직전에도 멈추지 않도록 만든 하이브리드 고가용성 아키텍처

## 구조

![Pick-Off 하이브리드 아키텍처](docs/images/architecture.png)

- 요청 경로: 사용자 → Route 53 → ALB → 온프레미스(허브 EC2 · WireGuard 터널 경유) / EKS → RDS MySQL · ElastiCache Valkey (두 환경 공용, Multi-AZ)
- 평시 가중치는 온프레미스 : EKS = 70 : 30이며, CloudWatch 경보나 빅매치 예약 시각에 Lambda가 ALB 가중치를 바꿈
- 두 환경이 모두 응답하지 못하면 Route 53 장애 조치로 CloudFront + S3 정적 점검 페이지를 보여 줌

| 상태 | 온프레미스 : EKS |
| --- | --- |
| 평시 | 70 : 30 |
| 온프레미스 느림 (Slow) | 30 : 70 |
| 빅매치 예약 | 20 : 80 |
| 빅매치 예약 중 느림 · 온프레미스 중단 (Down) | 0 : 100 |

## 저장소 구성

| 폴더 | 내용 |
| --- | --- |
| app/ | 애플리케이션 코드 (Spring Boot) |
| infra/ | Terraform 코드 |
| manifests/ | Kubernetes 매니페스트 (Kustomize · Argo CD) |
| docs/ | 캡처(docs/images) · 커밋 목록(docs/commits) |

프로젝트에서는 app · infra · manifests 를 저장소 3개로 나눠 운영했고, 이 저장소는 그 셋을 폴더로 모은 것임

## 측정 결과

| 항목 | 조건 | 횟수 | 결과 | 목표 |
| --- | --- | --- | --- | --- |
| Slow 전환 | 온프레미스 워커 2대의 WireGuard 인터페이스(wg0)에 tc로 응답 패킷 1.2초 지연 | 2 | 평균 4분 15초 (4분 24초 · 4분 6초) | 3 ~ 6분 |
| Down 전환 | 같은 방법으로 응답 패킷을 모두 버려 ALB 헬스 체크 실패 | 2 | 평균 4분 37초 (4분 59초 · 4분 16초) | 4 ~ 6분 |
| Slow 복귀 | 지연 제거 후 평시 가중치로 돌아오기까지 | 2 | 평균 10분 53초 (11분 21초 · 10분 26초) | 9 ~ 13분 |
| Down 복귀 | 패킷 버림 제거 후 평시 가중치로 돌아오기까지 | 2 | 평균 8분 3초 (8분 10초 · 7분 57초) | 7 ~ 9분 |
| 빅매치 전환 · 복귀 | 관리자가 예약한 시작 · 종료 시각 기준 | 2 | 1초 이내 | - |
| RDS 장애 조치 | Multi-AZ 장애 조치 | 1 | 18초 | 1 ~ 2분 |
| ElastiCache 장애 조치 | Multi-AZ 장애 조치 | 1 | 36초 | 1분 이내 |
| PITR 데이터 복구 (RPO) | RDS 특정 시점 복구 | 1 | RPO 98초 | RPO 5분 |
| 배포 시간 | Argo CD 수동 Sync, 온프레미스 | 1 | 3분 15초 | - |
| 배포 시간 | Argo CD 수동 Sync, EKS (DB Migration Job 포함) | 1 | 5분 50초 | - |
| 노드 확장 · 축소 | Karpenter, Pending Pod 발생 → 노드 생성 → 배치 / 시험 Pod 삭제 → 노드 정리 | 1 | 확장 45초 · 축소 362초 | - |
| 부하 테스트 | k6로 공개 API GET 요청, 평시 가중치 7 : 3, 800 RPS | 1 | 온프레미스 p95 0.22초 · 5xx 0% | 설계 목표 800 RPS |

- 전환 목표 시간은 판단에 필요한 데이터 포인트 수(1분 단위)에 CloudWatch 지표 도착 지연과 경보 평가 주기를 더해 정함 (Down은 ALB 헬스 체크 판정 시간 포함)
- 가용성 목표는 99.9%(30일 기준 허용 중단 43분 12초)이며, 장애 1회 중단은 최대 약 6분(Down 전환 목표 상한)이므로 AWS 인프라 전체 손실을 제외하면 충족 가능함

## 주요 판단

| 판단 | 고른 것 | 이유 | 감수한 것 |
| --- | --- | --- | --- |
| 주 환경과 평시 분산 | 온프레미스를 주 환경으로 두고 평시에도 EKS로 30% 분산 | 기존 VM을 활용하면서 EKS가 실제 요청을 처리하는지 상시 확인할 수 있고, 이미 떠 있는 Pod로 바로 전환 가능 | EKS 상시 운영 비용, 두 환경의 앱 버전 · DB 연결을 함께 관리 |
| 두 환경 연결 | 허브 EC2와 WireGuard 직접 구성 | 온프레미스에 고정 공인 주소가 없어 Site-to-Site VPN을 쓸 수 없고, Client VPN보다 비용이 낮음 | 허브 EC2가 단일 장애점이 됨 |
| 전환 기준 | 응답 지연(Slow)과 중단(Down)을 나눠 부분 · 전체 전환 | 느릴 때는 온프레미스도 투표를 저장할 수 있지만, 중단 시에는 모든 요청을 EKS가 받아야 함 | 가중치 변경 Lambda 로직 · 비용 추가 |
| 빅매치 대응 | 관리자가 예약하면 EventBridge Scheduler가 Lambda를 호출해 20 : 80 적용 | 인기 경기의 마감 시각은 미리 알 수 있어 피크 전에 EKS 비중을 높일 수 있음 | 예상보다 요청이 적어도 EKS가 더 많은 요청을 처리 |
| 복귀 방식 | 전환보다 엄격한 복귀 조건을 만족하면 자동 복귀 | 요청량 변동이 잦아 경보 해제 즉시 복귀하면 다시 전환될 위험이 있음 | 복귀가 늦어져 EKS 비용 증가 |
| 데이터 저장소 | 두 환경이 같은 RDS · ElastiCache 사용 | 전환 시 DB 승격이나 기록 병합이 필요 없음 | 온프레미스 요청은 AWS 왕복 지연 영향, 공용 DB 장애는 두 환경 모두에 영향 |
| ALB 관리 | Terraform으로 ALB 생성, EKS Pod는 TargetGroupBinding으로 등록 | Ingress로 만든 ALB는 VPC 밖 온프레미스 대상을 등록할 수 없음 | ALB를 직접 관리하는 운영 부담 |
| 노드 자동 확장 | 관리형 노드는 유지하고 부족할 때만 Karpenter로 노드 추가 | 전환 · 빅매치 시 EKS가 요청의 70 ~ 100%를 처리해, HPA로 늘린 Pod가 노드 부족으로 Pending에 머무름 | IAM 역할 · SQS · EventBridge 등 추가 리소스 관리 |
| NAT 게이트웨이 | 2a 가용 영역에 하나만 배치 | 사용자 요청 경로는 NAT를 거치지 않아, AZ별 NAT의 상시 비용보다 중단 영향이 작다고 판단 | 2a 장애 시 배포 · 확장 · 알림 · 외부 API 호출 · 새 로그인이 영향받음 |
| 전체 장애 안내 | Route 53 장애 조치 + CloudFront + S3 정적 점검 페이지 | 두 환경이 모두 중단돼도 연결 오류 대신 HTTPS 점검 안내를 보여 줌 | Route 53 헬스 체크 · CloudFront 비용, 전환 · 복귀에 최대 약 90초 |

## 알려진 한계

- 외부 API 장애 시 최신 경기 정보 수집 · 진행 중인 경기 반영 · 포인트 정산이 멈춤 — 경기 정보를 외부 스포츠 API에 의존하기 때문이며, 서비스는 DB 기준으로 동작해 이미 불러온 경기의 조회와 예측 참여는 가능함
- 보조 환경인 EKS 장애 시 경보로 알림만 받고 온프레미스로 트래픽을 옮기는 자동 조치는 없음 — 주 환경(온프레미스) 장애 대응을 우선해 설계함
- Slow 전환 기준(p95 1초)을 0.2초로 낮춰야 한다는 부하 테스트 결론을 반영하지 못함 — 부하 테스트를 전환 테스트보다 늦게 진행함
- NAT 게이트웨이가 하나뿐이라 해당 AZ 장애 시 새 로그인이 불가능하고 기존 로그인 세션만 유지됨 — 비용을 고려해 단일 NAT로 구성함
- AWS 인프라 전체 복구 시간(목표 1시간 이내)은 측정하지 못함 — Terraform 재구축 연습을 진행하지 못함
- 역할별 EKS Access Entry(조회용 · 운영용)는 만들었지만, 관리용 EC2의 관리자 권한 제거와 역할 전환 접속 강제는 적용하지 못함 — 작업량 때문에 추후 적용으로 미룸
- RDS(db.t4g.small)는 약 200 RPS를 넘으면 CPU 크레딧을 소모하는 버스트 구간에 들어감 — 설계 목표 800 RPS는 버스트 구간에서 처리함

## 맡은 일

| 이름 (GitHub 계정) | 맡은 부분 | 대표 작업 |
| --- | --- | --- |
| 김도현 (`devops-proj-dev`) | 인프라(network · data), 앱 설계, 모니터링 | • Terraform network · data 루트 (network · security · rds-mysql · elasticache-valkey 모듈)<br>• 앱 설계<br>• PrometheusRule 작성, Grafana 대시보드 구성 |
| 이준이 (`JUNI026`) | 인프라(eks · ci · alert), CI/CD, 모니터링, 기술적 과제 | • Terraform eks · ci · alert 루트 (eks 공식 모듈 · admin-ec2 · plan-ci-iam · alert 모듈)<br>• Terraform Plan CI, CI/CD 자동화 구축<br>• 온프레미스 클러스터 리소스 구성<br>• 모니터링 리소스 Terraform 구축, Trivy 적용 |
| 진호용 (`HoYongJin`) | 인프라(hybrid), 온프레미스 · 연결, 앱 개발, 경보, 기술적 과제 | • Terraform hybrid 루트 (hub-ec2 · alb · cloudwatch-sns · s3 · lambda 모듈)<br>• 온프레미스 구축 · 연결, 허브 EC2 설정<br>• 앱 설계 · 개발 · 테스트 작성<br>• 온프레미스 클러스터 리소스 구성<br>• 트래픽 전환 알림 구현, Loki 적용 |
| 최명수 (`MyungSu-2`) | 인프라(bootstrap · foundation · dns), Manifest(Base · EKS), 기술적 과제 | • Terraform bootstrap · foundation · dns 루트 (ecr · acm · secrets-manager · failover-dns · nacl 모듈)<br>• 공통(Base) · EKS 클러스터 리소스 구성<br>• PDB · Pod 분산 배치, Karpenter, App of Apps 적용 |

## 참고한 자료

| 참고한 것 | 쓴 곳 |
| --- | --- |
| 교육 과정 주강사의 실습 코드 · 문서 | infra/ 의 VPC · EKS 구성의 바탕 |

## 안내

- 이 저장소는 교육 과정 조직의 비공개 저장소에서 최신 코드를 옮긴 공개용 사본임
- 계정 ID · 주소 등은 `<aws_account>` 같은 자리표시자로 바꿨으므로 그대로 적용되지 않음
- 원본의 커밋 기록은 옮기지 않았으며, 기여 내역은 맡은 일 표와 docs/ 의 캡처 · 커밋 목록(docs/commits)을 참고

