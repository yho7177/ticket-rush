# 0008. 관측 설정은 전부 파일로 두고, 대시보드는 직접 만든다

- **결정:** Prometheus 스크랩 대상, Grafana 데이터소스·대시보드를 `infra/` 아래 파일과 provisioning으로 관리한다. 앱 구분 라벨(`application`)은 Prometheus 스크랩 설정에서 붙인다.
- **이유:** `docker compose up` 한 번으로 누구나 같은 화면을 얻고, 대시보드 변경도 코드 리뷰 대상이 된다. 라벨을 Prometheus 쪽에서 붙이면 앱 코드·설정을 건드리지 않는다.
- **대시보드:** 공개 대시보드를 가져오지 않고, 실제로 노출되는 지표(heap, CPU, GC, 스레드, HTTP, Hikari)만으로 작은 JVM 대시보드를 만들었다. 지표 이름이 바뀌어도 어디를 고칠지 바로 보인다.
