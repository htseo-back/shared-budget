# 공동생활비 가계부

두 사람이 함께 쓰는 공동생활비(월 70만원, 그중 장보기 40만원)를 쓴 만큼 깎아 남은 돈을 보여 주는 홈 화면 웹앱.

- 화면: `docs/` (GitHub Pages가 이 폴더를 그대로 보여 줌. 빌드 단계 없음)
- 장부: Supabase (`supabase/schema.sql`)
- 자동 입력: 갤럭시 앱 '공동생활비'(`android/`)가 카드 결제를 공동/개인으로 나누고 공동만 보냄. 약속은 [notes/ANDROID.md](notes/ANDROID.md)
- 품목 수집: 집에 둔 수집 폰(`collector/`)이 쇼핑 앱에서 품목을 읽어 그 결제에 붙임
- 직접 입력: 웹앱의 "지출 기록하기"
- 파일 담당과 함수 약속: [notes/CONTRACT.md](notes/CONTRACT.md)

비밀번호·연결 코드는 이 저장소에 넣지 않는다. `docs/js/config.js`의 키는 공개돼도 되는 publishable 키다.
