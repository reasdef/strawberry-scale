# StrawberryScale (MY_SCALE BLE 딸기 선별기)

## GitHub 웹에서 바로 APK 빌드하기
1. 이 압축 파일의 압축을 푼 뒤, 내부 파일과 폴더(`.github` 포함)를 새 GitHub 저장소 루트에 업로드합니다.
2. GitHub 웹 업로드(`Upload files`)는 숨김 폴더(`.github`)가 빠질 수 있으므로, `.github/workflows/build-apk.yml`이 저장소에 올라갔는지 확인합니다(빠졌다면 `Add file -> Create new file`로 `.github/workflows/build-apk.yml`만 추가).
3. 저장소 상단 `Actions` 탭에서 `Build Android APK` 실행이 완료되면 `Artifacts`에서 `strawberry-scale-apk`를 내려받아 압축을 풀고 `app-debug.apk`를 폰에 설치합니다.
