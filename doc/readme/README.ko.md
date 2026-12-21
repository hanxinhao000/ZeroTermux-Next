[English](../../README.md) · [简体中文](README.zh.md) · [Français](README.fr.md) · [Bahasa Indonesia](README.id.md) · [日本語](README.ja.md) · 한국어

<p align="center">
  <img src="../icon/zerotermux-next-icon.svg" width="72" alt="ZeroTermux-Next">
</p>

<h1 align="center">ZeroTermux-Next</h1>

<p align="center">
  <strong>처음부터 다시 만든 새로운 터미널 경험</strong><br>
  ZeroTermux를 새롭게 설계한 Android용 Linux 환경 관리 도구입니다.
</p>

<p align="center">
  Android 8.0+ · arm64-v8a · GPL-3.0
</p>

## 주요 기능

- **배포판 및 호환 Termux**: Linux 배포판 다운로드와 공식 저장소를 사용하는 호환 Termux 환경을 지원합니다.
- **다중 실행 엔진**: 동일한 배포판 rootfs를 PRoot, chroot-ng, ruri chroot 간에 전환할 수 있으며 재사용 가능한 런타임 프로필을 제공합니다.
- **로컬과 SSH 통합 관리**: 홈 화면에서 로컬 환경과 SSH 호스트를 함께 관리하며 다중 세션, IME 조합 입력, 물리 키보드, 자동 재연결을 지원합니다.
- **백업 및 암호화 동기화**: 환경을 개별적으로 내보내고 가져올 수 있으며 시스템 파일 선택기에서 홈 디렉터리에 접근할 수 있습니다. 설정과 AES-GCM 암호화 SSH 키는 WebDAV, Cloudflare Workers 또는 SFTP로 동기화됩니다.
- **플러그인 및 AI 도우미**: 플러그인으로 색상 테마, 확장 키, 패널, 터미널 동작, 홈과 런처 진입점, 백그라운드 작업을 확장할 수 있습니다. 의존 플러그인은 자동으로 설치되고 플러그인 자격 증명은 기기에 암호화되어 저장됩니다. 터미널 AI 도우미는 OpenAI 또는 Anthropic 호환 API로 여러 차례 대화를 이어 갈 수 있습니다.
- **원격 접근 및 MCP**: 같은 로컬 네트워크에서 페어링한 브라우저로 환경, 세션, 설정을 관리하고, 다른 AI 클라이언트를 MCP로 연결할 수 있습니다. 권한 템플릿으로 각각 할 수 있는 일을 제한하며, 명령은 휴대폰에서 확인한 뒤 실행됩니다.
- **다국어 인터페이스**: 중국어 간체, 영어, 프랑스어, 인도네시아어, 일본어, 한국어를 지원합니다.

## 설치 및 요구 사항

현재 개발 중이며 정식 버전은 아직 출시되지 않았습니다.

- **Android**: 8.0(API 26) 이상
- **지원 아키텍처**: `arm64-v8a`
- **PRoot(기본값)**: 루트 불필요, 가장 높은 호환성
- **chroot-ng(실험적)**: 루트 불필요, `arm64-v8a` 전용, 시스템 지원 필요; 파일 작업은 PRoot보다 2~5배 빠름([측정 결과](../runtime.en.md#performance-of-chroot-ng-and-proot))
- **chroot(ruri)**: 루트 필요, 선택하거나 실행할 때만 권한 요청

## 기존 ZeroTermux에서 마이그레이션

- 기존 ZeroTermux의 `.tar.gz`, `.tar.bz2`, `.tar.xz` 백업 파일과 일반 rootfs 압축 파일을 가져올 수 있습니다.
- 기존 백업에 포함된 배포판은 기본적으로 독립 환경으로 분리되며 Termux 환경은 선택적으로 함께 가져올 수 있습니다.
- 내보낸 Termux 환경은 기존 구조를 유지하므로 기존 ZeroTermux에서도 복원할 수 있습니다.

## 소스에서 빌드

JDK 17, Python 3, make, Android SDK(CMake 및 지정된 버전의 NDK 포함)가 필요합니다. 자세한 내용은 [개발 가이드](../development.en.md)를 참고하세요.

```bash
python3 tools/upstream.py prepare
./gradlew :app:assembleDebug
```

## 문서

- [설계 문서](../design.en.md): 제품 방향, 화면 규칙, 문구 지침
- [아키텍처](../ARCHITECTURE.en.md): 디렉터리 구조, 계층, 제약 조건
- [런타임 코어](../runtime.en.md): 실행 엔진, 백업 형식, 동기화, 카탈로그
- [플러그인 개발](../plugins.en.md): 패키지 구조, 확장 지점, 스크립트 규약
- [개발 가이드](../development.en.md): 로컬 빌드, 디버그 도구, 검증 방법
- [업스트림](../upstreams.en.md): 의존성 출처, 버전, 라이선스

## 기여하기

- **이슈 및 코드**: [CONTRIBUTING.en.md](../../CONTRIBUTING.en.md)를 참고하세요. 확장 지점으로 구현할 수 있는 기능은 플러그인으로 작성합니다.
- **번역**: 코드를 작성할 필요 없이 `translations/`의 CSV 표를 편집하면 됩니다. 자세한 방법은 [Translations](../../CONTRIBUTING.en.md#translations)를 참고하세요.
- **AI 도구 활용**: 작업 전 AI 도구에 [AGENTS.md](../../AGENTS.md)를 먼저 읽혀 주세요.

## 라이선스 및 감사의 글

이 프로젝트는 [GPL-3.0](../../LICENSE) 라이선스로 배포됩니다.

Termux, ZeroTermux, PRoot, chroot-ng, ruri 등 여러 오픈소스 프로젝트를 기반으로 합니다. 전체 출처는 [업스트림](../upstreams.en.md) 및 [자료 출처](../development.en.md#material-sources)를 참고하세요.
