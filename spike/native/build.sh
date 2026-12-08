#!/usr/bin/env bash
# 빌더 컨테이너에서 bootJar 와 nativeCompile 을 차례로 돌리고 시간과 메모리를 기록한다.
# GitHub 공개 레포 표준 러너(4 vCPU · 16GB)에 맞춰 --cpus 4 로 제한한다. 메모리는 Docker VM 상한(약 7.6GB)을 넘을 수 없어 제한하지 않고
# cgroup memory.peak 로 최대치를 잰다. native-image 자체가 출력하는 Peak RSS 도 로그에 남는다.
#
# 사용: spike/native/build.sh [cold]   — cold 면 Gradle 캐시 볼륨을 지우고 시작한다(CI 첫 빌드 상당)
# 결과: spike/native/out/{pinq_backend, app.jar, build.log}
set -euo pipefail
cd "$(dirname "$0")/../.."
ROOT=$PWD
OUT=$ROOT/spike/native/out
mkdir -p "$OUT"

docker build -q -t pinq-spike-builder -f spike/native/Dockerfile.builder spike/native >/dev/null
if [[ "${1:-}" == cold ]]; then docker volume rm -f pinq-spike-gradle >/dev/null; fi
docker volume create pinq-spike-gradle >/dev/null

# native-image 는 기본으로 머신 메모리의 약 75% 를 힙으로 잡는다. 7.6GB Docker VM 에서 그대로 두면(6.21GB) Gradle JVM 과 합쳐
# 커널 OOM(exit 137)으로 [2/8] 분석 단계에서 죽었다(2026-12-08 1차). 16GB 러너에서는 해당 없음. NI_XMX 로 바꿀 수 있다.
docker run --rm --cpus 4 -e NATIVE_IMAGE_OPTIONS="-J-Xmx${NI_XMX:-5g}" \
  -v "$ROOT":/src:ro -v pinq-spike-gradle:/gradle -v "$OUT":/out \
  pinq-spike-builder bash -c '
set -euo pipefail
mkdir -p /work && cd /src && tar --exclude=./build --exclude=./.gradle --exclude=./spike/native/out -cf - . | tar -xf - -C /work
cd /work
t0=$(date +%s)
./gradlew --no-daemon -q bootJar -x test
t1=$(date +%s)
./gradlew --no-daemon nativeCompile -x test
t2=$(date +%s)
cp build/libs/pinq_backend-0.0.1-SNAPSHOT.jar /out/app.jar
cp build/native/nativeCompile/pinq_backend /out/pinq_backend
echo "BUILD_TIME bootJar=$((t1-t0))s nativeCompile(processAot 포함)=$((t2-t1))s"
echo "CGROUP_MEMORY_PEAK $(( $(cat /sys/fs/cgroup/memory.peak) / 1048576 ))MB"
ls -la /out/pinq_backend /out/app.jar
' 2>&1 | tee "$OUT/build.log"
