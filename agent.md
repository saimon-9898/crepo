# agent.md — CloudStream plugin repo (crepo) working memory

Supervisor model: **Deepseek 4.1 flash free** (user-designated). Requested sub-agents (OpenCode
Go / personal, free tier): **Beam free**, **Subq savant 1.4 free**, **Seaglass alpha free**,
**Tidepool Alpha Free**, **hy4 flash free**, **Big Pickle free**. Divide independent work across
agents; supervise, verify, integrate. Fall back to direct implementation if a worker is unavailable.

## Project
- Root: `/data/data/com.termux/files/home/crepo`. CloudStream extension repo. One plugin per
  top-level dir; shared sources in `_ortak`. Build: `./gradlew :<Plugin>:make`. Publish on push
  to `master` via GitHub Actions → generated `plugins.json` + `*.cs3` on `builds` branch.
- Build offline locally with `--offline --no-daemon --no-watch-fs`, `-q`, `--project-cache-dir`
  under `/data/data/com.termux/files/usr/tmp/opencode/`. NOTE: `--project-cache-dir` requires
  `--no-watch-fs`. Prefer `/data/data/com.termux/files/usr/tmp/opencode` over `/tmp` (read-only).
- Required local edits restricted to the provider dirs unless told otherwise. Never commit/push
  unless explicitly asked. (User later authorized commit+push; token `ghp_…` for `saimon-9898/crepo`.)
- JavGuru = `JavGuru/src/main/kotlin/com/kraptor/JavGuru.kt` (+ `JavGuruPlugin.kt`), pkg `com.kraptor`.
- Javseen = `Javseen/src/main/kotlin/com/byayzen/Javseen.kt` (+plugin), pkg `com.byayzen`.
- Javtiful = `Javtiful/src/main/kotlin/com/byayzen/Javtiful.kt`, pkg `com.byayzen`.
- Reference provider: `SexTB/src/main/kotlin/com/byayzen/Sextb.kt`.

## CloudStream API facts (verified by javap on cached cloudstream.jar)
- `MainAPI`: `mainPage`, `getMainPage(page, MainPageRequest)`, `search(query,page): SearchResponseList`,
  `load(url): LoadResponse?`, `loadLinks(data, isCasting, subtitleCallback, callback): Boolean`.
  `newMovieLoadResponse`, `newTvSeriesLoadResponse`, `newEpisode`, `newMovieSearchResponse`,
  `newTvSeriesSearchResponse`, `newExtractorLink`, `fixUrl`, `fixUrlNull`. `addActors`.
- `LoadResponse`: `tags`, `recommendations`, `actors`, `plot`, `posterUrl`, `posterHeaders`, `year`,
  `duration`, `backgroundPosterUrl`, `score`. **No** provider-settable title for the
  "Related works" section. **No** provider filter API (`getFilterList` absent). Filters in the app
  are generated from provider-supplied categories; sorting/filters cannot be forced app-side.
- `ExtractorLink`: `getVideoSize(...)` exists for the **app** to compute size; no provider size field.
  No provider rendering for download speed / ETA / "fast|slow". Those are app (Kotoro/CloudStream)
  features, not plugin-controllable. Labels like "Related works" are app UI strings.

## JavGuru source recon (jav.guru, WordPress + GeneratePress + JG theme)
- Listing cards: `div.inside-article` with `div.imgg a`, `h2 a`, `img`, `a[rel=tag]`. 24/page.
  Pagination `/page/N/`, `a.page-numbers`, `rel=next`. Main `h1.page-title`.
- Article (`/<id>/<slug>/`, truncated slugs 302→canonical): title `h1` (class `titl`, NOT `tit1`),
  poster `div.large-screenshot img`, description `div.wp-content p` (Jsoup `p:not(:has(img))` OK;
  page itself contains innocuous `wpDiscuz` string `"Too many requests. Please slow down."` —
  **must not** use naive rate-limit substring matching!). Facts in `div.infometa`; tags
  `li.w1 a[rel=tag]`, `a[rel=category tag]`; `a[rel=maker]/a[rel=studio]`; Release Date.
  Actor/profile links `a[href*=/actress/]`, `a[href*=/actor/]`. Related videos
  `div.javbox div.woo-sc-related-posts li`. Embeds: JSON `"iframe_url":"<base64>"` +
  `a.wp-btn-iframe__shortcode`. Link servers: searcho token (`base`,`rtype`,`cid`,`keys` →
  reversed token → 302 → e.g. `javclan.com`, `streamhihi`, `maxstream`, `vidara`, `playmogo`,
  `juliaeachsomeone`); packer (Dean Edwards) fallback. Register `Javclan`, `MyCloudZ`, `Streamwish`
  etc.
- Actress profile `/actress/<slug>/`: h1 `Name (N)`, `.cp-stat-pill` **Age: N**, `G-Cup`
  (`a.cp-stat-pill[href*=/cup-size/]`, href `/cup-size/g`, letter = URL tail), `150 cm`,
  `.cp-stat-pill.video-count` **N Unique Videos**; `.clean-socials`. Profile videos
  `div.inside-article`, 24/page `/actress/<slug>/page/N/`. Pagination `a.page-numbers`.
- **Filter & sort** (`#filter-container`, JS-applied query params; reset `/page/N/`, `paged`;
  clear `category_name`,`cat`; combinable `genre` + `cast`):
  - filter `data-type=filter`, `data-key=genre|cast|clear`, `data-value`. Genre values on site:
    `jav`,`amateur`,`fc2`,`english-subbed`,`decensored`,`4k`,(+`subs`,`mosaic`… per actress);
    `cast=single|multi`; clear removes `genre`,`cast`. Sample: `?genre=amateur&cast=single`.
  - sort `data-type=sort`, `data-value="orderby=X&order=DESC"`. X ∈ `date`, `views-monthly`,
    `views`, `likes`, `likes-monthly`, `dislikes`, `comment_count`, `rdate`. Verified orderby
    reorders results. Sample sort `?orderby=views&order=DESC`.
- `/cup-size/<x>/` (e.g. `/cup-size/g`, no trailing slash; h1 `Cup-size: G (N)`), paginated
  `/cup-size/<x>/page/N/`. `/jav-actress-list/`: `div.actress-page > div.actress-box a`, 30/page
  `/jav-actress-list/page/N/`, name `span.actrees-name`, poster `div.actress-pic img`, `N videos`;
  ~606 pages. `a.page-numbers` hrefs root-relative `/jav-actress-list/page/N/`.

## Session log (2026-12-12)
- **Sub-agents UNAVAILABLE.** `go-beam-free` → `Model unavailable: opencode-go/beam-free`;
  `go-hy4` → `The OpenCode Go subscription for this API key's workspace has ended`. Same as
  checkpoint. Supervisor implements + verifies directly. Requested workers not used; user asked
  for it. Versions recorded; no fabricated results.
- **FIXED load-returns-null** (JavGuru v25; same hardening applied to Javseen v13, Javtiful v9):
  `isRateLimited` was naive substring match; jav.guru embeds wpDiscuz i18n
  `"Too many requests. Please slow down."` on every article → `getText` returned null → `load`
  null. Now rate-limit fires only on real block pages. Fixed title class (`titl`, `h1.tit1`
  falls back to `h1`, title `ifBlank`). Full browser `mainHeaders`. `load()` exception→null →
  but cause removed. Jsoup `p:not(:has(img))` verified OK; description has safe fallback;
  `div.wp-content` present.
- **JavGuru v25 additions:**
  - `tags` now includes actor/actress name(s); clickable profile recommendation (no `Actress:`
    prefix); `actors`. Recommendation section header `Related works` + filter sheet + download
    UI are app-side (cannot rename/extend from plugin). Requested rename `🌊এই মাগীর ভিডিও💦`
    cannot be applied from plugin.
  - Profile: Age, **cup size** `G-Cup`→`/cup-size/g`, height, unique videos; **filter & sort**
    scraped from `#filter-container`; query-preserving `pageUrl`; `withQuery`; recommendations
    `Filter: <label>`, `Sort: <label>`, `All (Clear Filter)`, `Next Page`, `Cup…`; `genre`,
    `cast`, `orderby`, `order`, `paged`, `category_name`,`cat`; orderby values `date`,
    `views-monthly`, `views`, `likes`, `likes-monthly`, `dislikes`, `comment_count`, `rdate`.
    Live-verified filter + sort + combination + filtered pagination.
  - `/cup-size/<x>` listing routed; `/jav-actress-list/` directory + `getMainPage`, 30/page,
    `div.actress-box`, `span.actrees-name`, `div.actress-pic img`, `N videos`, `/page/N/`.
  - `loadProfile` collects EVERY page (max 40 pages); filtered/sorted variants paginated.
- **Javseen v13:** `tags += actorNames`. (Pornstar directory + `Actress:` search + all-video
  profile + `?page=N` + embeds + packer fallback already present.)
- **Javtiful v9:** `tags += actress names`. (Actress profile `?page=N`, `div.video-card`, all
  videos, `watch-actor-card`, tags/categories, related + actress cards; `watch-config`
  playback `ticket`, `videoId`, synthesized `/video/<id>/playback`, relative `src`, fallback,
  verified `206`.)
- **Download features (app-side, NOT plugin):** estimated file size on HLS/other sources
  (app can call `ExtractorLink.getVideoSize`; nothing for provider to set); speed quality
  fast/slow; downloads page live speed + ETA. Source/plugin can only supply correct links,
  headers/referer, type, quality, and accurate `duration`.
- **Filter section:** app-side sheet; no `MainAPI` filter API. We expose equivalent
  filter/sort as navigable recommendation shortcuts per source (JavGuru full; parity where
  source exposes it). "Any source/plugin" cannot be forced app-wide from one plugin.
- **Repo state:** `652bfd7` (v24 / Javseen 12 / Javtiful 8) pushed to `master`; `builds` had
  24/12/8. Now committing + pushing v25 (JavGuru) / v13 (Javseen) / v9 (Javtiful) + `agent.md`;
  full `make` rebuild EXIT=0. Pre-existing `gradlew` mode change untouched. Scratch removed.

## Known boundaries
- Cannot rename app section header "Related works". Cannot implement app filter sheet. Cannot
  render download size/speed/ETA in app. Plugin supplies data; app renders.
- Sub-agents: earlier attempts failed ("workspace subscription ended"). Re-testing.

## Commands
```
./gradlew :JavGuru:make :Javseen:make :Javtiful:make :SexTB:make --offline --no-daemon --no-watch-fs -q
```
Verify remote: `curl -sL .../builds/plugins.json | python3 -m json.tool`

## Animez app (formerly kotoro-dev / Kototoro), repo `github.com/saimon-9898/animez`
- Separate Android app; source cloned at scratch `animez`. Namespace `org.skepsun.kototoro`.
  Built-in instructions `AGENTS.md` + `CLAUDE.md`. Groovy `app/build.gradle`. Build with
  `sh gradlew` (Termux `/usr/bin/env` shim); `sdk.dir=~/android-sdk`. `:app:compileDebugKotlin`.
- **App name correction:** my earlier "no app source / cannot rename / filters unsupported" was
  wrong. In animez we CAN implement app-side changes. Filter sheet `FilterSheetRoute`, coordinator
  `FilterCoordinator`, `ContentListFilter`, `ContentListFilterOptions`, `ContentListFilterCapabilities`.
  `SortOrder`. `CloudstreamContentRepository` renders CloudStream providers.
- **Rename** applied: `R.string.details_related_works` → `🌊এই মাগীর ভিডিও💦`. `related_works`
  (Related Works) separate key. Weblate; changed default `values` only.
- **Actress matching** applied in `CloudstreamContentRepository.actressProfileUrl`:
  `ACTRESS_TAG_PREFIX = "Actress:"`; tag `X` matches rec `Actress: X`; extended fallback matching
  rec named `X` (e.g. `G-Cup`). `tags` + rec both supplied. **Crepo JavGuru v26** restores
  `Actress: <name>`. Other providers (Javseen `Actress:`, Javtiful `Actress:`, SexTB `Actress:`)
  already conform; plain `tags` added in Javseen v13 / Javtiful v9.
- **Filters** applied in `CloudstreamContentRepository`: `getFilterOptions` already exposes source
  `mainPage` section tags (`cloudstream-section:N`, `ContentTagGroup`, `isExclusive`); `loadMainPage`
  already honors `filter.tags` `selectedSectionIndex`. Added `isMultipleTagsSupported`. `sortOrders`
  expanded `RELEVANCE + ALPHABETICAL(+_DESC) + RATING(+_ASC)`; `applySort`. **CloudStream has no
  provider filter/sort API** (checked cloudstream3 jar + animez `cloudstream3-library-jvm`); app can
  only offer source sections + client-side sort + match provider-emitted `Filter:`/`Sort:` recs;
  per-source filters are provider-specific. Crepo JavGuru emits `Filter:`/`Sort:`/`Cup`/cup-size
  recommendations for profile pages.
- **Downloads** applied:
  - `DownloadDialogViewModel.describe`: size for **MP4 + HLS** + other `probeSize`; HLS size
    `probeHlsSize` (BANDWIDTH×duration or sampled segment; `Est.`), speed `probeSpeedQuality`
    (Fast ≥1.5 MB/s, Normal ≥400 KB/s else Slow; measured 256 KB Range probe; HLS first segment);
    rendered in `label`. `MAX_DESCRIBED_FILES=12`.
  - `DownloadState` + `speedBytesPerSecond`, `DATA_SPEED`, `getSpeed`. `DownloadWorker`
    `transferSamples`, `transferSpeedBytesPerSecond`, `onTransferBytes`, `SPEED_WINDOW_MS=3000`;
    byte instrumentation in `downloadDirectVideo`, `downloadHls`. `publishState` attaches speed
    when `isParticularProgress`. `DownloadsViewModel`, `DownloadItemModel` `formatSpeed`,
    `speedQuality`, `formatEta`, `hasSpeed`, `getEtaRemainingSeconds`. `DownloadsScreen` renders
    **Speed · Fast/Slow/Normal · ETA**; ETA already `RealtimeEtaEstimator` (absolute
    `System.currentTimeMillis()+etl`, `DateUtils.getRelativeTimeSpanString`, `isStuck`, `NO_TIME`).
  - Both **download source** + **downloads page** features applied, independent of provider.
- **Sub-agents retested**: `go-beam-free`, `go-hy4` still `Model unavailable` /
  `OpenCode Go subscription ended`. Supervisor implements. 

## Final verification (2026-12-12)
- **Animez** `saimon-9898/animez`, branch `feat/cloudstream-filters-downloads-rename`, commit
  `0af031b`, pushed. CI `verify-branch`: full `assembleDebug` + unit tests + APK = **success**
  (https://github.com/saimon-9898/animez/actions/runs/48871967801). Feature changes + agent.md
  only; scratch workarounds (`settings.gradle`, `gradle-daemon-jvm.properties`, `local.properties`,
  foojay removal) restored, NOT committed. PR: .../pull/new/feat/cloudstream-filters-downloads-rename.
- **Crepo** `master` `9d87656`, pushed. CI `Build` = **success**. `builds` published:
  **JavGuru 26 / Javseen 13 / Javtiful 9 / SexTB 26**. Pre-existing `gradlew` mode change
  untouched. No pushes to app repo `master`, only `feat/**`.
- **App-side rename** `🌊এই মাগীর ভিডিও💦` (Related works); **actress** tag→profile incl.
  `Actress:`, name-match, `G-Cup`→cup-size (+provider cup recs); **filters/sorting** safe subset
  for CloudStream (source sections + applied selection + client-side sort + match provider
  `Filter:`/`Sort:` recs; JavGuru emits); **downloads**: source size est. (MP4/HLS/other) +
  Fast/Slow/Normal + duration; live speed + ETA + quality on downloads; speed measured;
  both download source + downloads page. **CloudStream can't** provider-filter/sort server-side;
  exact provider ordering/size can't be guaranteed; app rename affects `details_related_works`.
- **Sub-agents unavailable**; work implemented + verified by supervisor; CI on GitHub verified.

## Round 4 (2026-12-12) provider fixes
- **JavGuru 27**: `followRedirects` cache-busts `searcho/` URLs + `Cache-Control/Pragma: no-cache`.
  Cause: CF cached empty 200 on exact token URL → 200 no Location → no media. Verified with
  buster: `302 BYPASS` to mirror.
- **Playback chain (URE-051 example)**: 5 mirrors. STREAM VO → `javlesbians.com` (Voe) →
  `<script type="application/json">` obfuscated; Voe `decryptF7` (rot13 → replace `@$^^~@%?*~!!#&`
  with `_` → drop `_` → base64 → charShift(-3) → reverse → base64) yields
  `source` = `master.m3u8` (probe 206). STREAM SB → `javclan.com` → packer → m3u8 404 / master.txt
  SSL EOF (mirror media dead). VOE extractor registered for `javlesbians.com` in `_ortak`.
  Animez `CloudstreamContentRepository.toPage()` maps each ExtractorLink to a selectable
  server page (`playbackLabel = name`, quality, headers) for play/download.
- **animez**: tag `key`=http(s) opens profile directly (`DetailsScreen`); `isCloudstreamStructuredLocator`
  JSON-only so `[CODE] Title` keeps its name; `MainShellScene` inline `FilterSheetRoute`
  (`viewModel.filterCoordinator`); `AppRouter.showFilterSheet` = anchored 88% sheet.

## Round 6: on-device diag proves zero links (all mirrors none)
- PlaybackDiagFile (/sdcard/Download/kototoro/kototoro-diag*.txt) shows JavGuru + Javseen
  loadLinks returning false with Diag all-none on device, while external resolution of the
  same articles yields playable m3u8 (SB javclan packer 200, VO Voe 206, LU streamhihi 200,
  JK maxstream 200). Divergence is in-app (redirect handling / request layer), not source.
- JavGuru 28: followRedirects now sends the real embed Referer (was the server label),
  adopts res.url when the client followed a 302 internally, and resolveServer falls back to a
  followed fetch when the gateway redirect is not seen. Diag subtitle now encodes the failing
  stage per mirror (embedNull/noCfg/noToken/redirSame/targetEmpty/extNone/packNull/packMissN:code).
- Javseen 14: diag encodes last probe code per host (none:p<code>).
- Next: user refreshes repo, opens MIDA-893 once; diag file names the stage; fix that stage.

## Round 7 (2026-12-14) WowXXX v2 — synced with wowxxx.to
- Sub-agents UNAVAILABLE again (all go-*/implementer/verifier: "OpenCode Go subscription ended",
  incl. REA browser tools absent from session). Supervisor recon + implementation + verify direct.
- Live recon (curl, mobile UA): video `.block-details .info` = Channel a.btn_sponsor->/sites/,
  Network a.btn_sponsor_group->/networks/, Categories a.btn_tag->/categories/, Pornstars
  a.btn_model->/models/. Model `/models/<slug>/[/<cat>/][/<sort>/][/<page>/]` base=Most Viewed;
  Category base=Most Viewed (+most-relevant); Site base=Latest, chips=sibling sites (NO
  /sites/<slug>/<cat>/ — 404); Network chips=member sites, NO /networks/ index (404).
  Network slugs often slug+"-com"/flattened ("Nubile Films"->nubilefilms-com) — probe candidates
  [slug, slug-com, flat-com, flat] + companion-entity cache from scraped hrefs. Numeric
  category slugs are real ("50+") — do not route /categories/<n>/ to directory.
- WowXXX v2 (was v1, tags always empty: read nonexistent /tags/): video tags = plain cats/models
  + "Category:/Channel:/Network:/Model: X"; recs = entity cards first, then related; addActors.
  Model/site/network/category pages = **MovieLoadResponse only (NO TvSeries/episodes — user:
  no Episode List in Kotoro)**; recs = videos + exact-href .tags-related chips + .sort cards +
  Next Page (.pagination li.next a). Tags "<Name> · Category|Sort|Page: X" -> search() rebuilds
  URL preserving other dimension. Dirs /models/ .list-models, /sites/ headline blocks,
  /categories/ .list-categories; mainPage adds Pornstars/Sites/Categories + "#networks"
  (scrapes homepage a.sites__item). search(query,page) replaces single-arg; loadLinks hardened
  (label quality, dedupe, get_file fallback, suspend emit). Build `:WowXXX:make` EXIT=0, cs3 46K.
  Pushed master `3944759`; CI verified `builds/plugins.json` WowXXX **v2** (46961 B). (GooglePhotos
  `9085557` landed on top after, unrelated.) Push auth workaround: stored `gh` token invalid and
  the repo PAT lacks `read:org` (gh login refuses); URL-token push fails because github.com
  redirects and strips userinfo, and the global `!gh auth git-credential` helper returns the stale
  token. Working: `git -c credential.helper= -c credential.helper=<tmp helper>` where the helper
  echoes `username=saimon-9898` / `password=$TOKEN` from env, push
  `https://github.com/saimon-9898/crepo.git/`.
- **WowXXX v3 hybrid fix (user feedback):** Movie-only listings rendered in Kotoro as
  "Videos (1) 0/1" + dead Play (screenshot: Giselle Palmer), videos buried in Related grid.
  User chose hybrid over earlier no-episode-list instruction: `loadListing` now returns
  TvSeries with episodes = every video (walks all pages, cap `MAX_LISTING_PAGES=40`,
  segment-aware base strip so `/categories/50/` keeps its slug) AND duplicates the same
  videos in recommendations (+chips/sorts/Next Page). Directories stay Movie. Build EXIT=0.
- **WowXXX v4 tag dedupe (user screenshot):** video tags were doubled (plain + prefixed
  `Category:/Model:/Channel:/Network:`). Now single plain-name set in bullet order
  (categories, network, channel, models); entity/chip rec cards also plain-named; listing
  tags plain (keeps `· Sort:` companions). `search()` plain resolution: cached
  `/categories/` index exact-name -> category page videos (paginated); else entity probe
  (models>sites>networks, slug/-com/flat candidates, session miss-cache) -> entity card +
  text results. Prefixed parsers kept for compat. NOT provider-controllable in Kotoro:
  per-tag colors and details-page layout (Related = horizontal slide; homepage = 2-col grid)
  — those are animez app rendering (no source checkout on device; APKs only in ~/animez-apks).
- **WowXXX v5 (user: only page-1 videos; chips/sort missing):** walk bug — page 1 pre-seeded so
  `added==0` broke the loop before page 2 (Giselle: 24 shown of 45; p2 has 21, p3 404). Fixed:
  break only when `added==0 && p>1`. Chips+sorts moved FIRST in recommendations (before videos).
  Every web chip + sort now also emits a tappable tag: model `<Name> · Category: X` /
  `<Name> · Sort: X` for ALL chips (pattern-A search preserves the other dimension, e.g.
  `/models/giselle-palmer/facial/latest-updates/`); site/network sibling/member names plain;
  category related names plain. Tag row is the prominent surface in Kotoro details.
- **WowXXX v6 short tags + context resolution (user screenshot):** v5's long
  "Name · Category: X" tags took one row each and Kotoro showed a search popup (no card-name
  match). Now listing tags are SHORT plain labels (chip names + sort labels, flow several per
  row like web). `search()` resolves them against companion `lastListing` (set in loadListing,
  cleared on video/dir loads): model chip -> `/models/<slug>/<cat>/[sort]/`, sort label ->
  preserve category, site/network chips -> sibling site probe. Plain tag text now equals the
  chip card names in recommendations, so Kotoro can open the card directly. True in-place
  refilter of the same details screen is impossible provider-side (static load result).
- **GooglePhotos v9 (user: "not working, try other methods" after cookie paste; screenshot showed
  "cookies saved but validation failed" + account index 1):** root cause = old `bootstrap()` required
  the final URL to contain the configured `/u/N/` marker, but Google serves/clamps a single-account
  session from `/u/1/` at `/u/0/` (or redirects), so the check returned null on valid cookies.
  Now `bootstrap()` trusts the final URL and adopts its slot; new `bootstrapAny()` walks every slot
  (`/u/0..7`) and the working index is persisted (`GPAuth.setAccountIndex`) by validation and by
  `session()`. Added an in-app **Diagnose session** report (per-slot HTTP code, login redirect,
  WIZ/SNlM0e/initData/batchexecute flags, HTML length, which auth cookie names are missing — never
  cookie values) + **Copy report**, `KEY_VALIDATED` so the status line no longer says "Signed in" for
  an unchecked cookie, one-shot auto-validate when settings opens, clipboard auto-fill in Paste
  cookies, `#HttpOnly_` support in Netscape exports (auth cookies are HttpOnly), and diagnostics
  pointers in the failure toasts. Build EXIT=0, cs3 104446 B, zero blocked host descriptors.
- **GooglePhotos v10 (user's v9 diagnostics screenshot):** cookies were complete (SID/HSID/SSID/APISID/
  SAPISID + __Secure-*PSID) yet every slot `/u/0..7` returned HTTP 200 at
  `www.google.com/photos/about/` — verified from agent that this exact redirect is Google's
  *signed-out* landing (unauthenticated `/u/N/` -> `/` -> about), so Google rejects the session.
  v10 sends cookies through NiceHttp's `cookies` param as well as the header (`cookieMap`), and
  diagnostics now print a **VERDICT** line + auth-cookie value lengths + a `postman-echo/httpbingo`
  header-arrival check + a `/albums` probe (signed-out vs WIZ). Cookie help rewritten to gpwc's
  incognito procedure (sign in in private window, open album list, export all incl. HttpOnly,
  close window) because Photos sessions are short-lived. Build EXIT=0, cs3 111634 B, no blocked
  host descriptors. Next: user re-exports fresh cookies (the leaked password was changed, which
  revokes every exported session) and re-runs Diagnose.
- **GooglePhotos v10 follow-up (security):** the first v10 push had the diagnostics echo probe send the
  real Google Cookie to postman-echo; replaced with a harmless `gp_transport_probe=1` cookie so no
  session data ever leaves Google. Verdict now says whether a Cookie header reaches an echo server at
  all, using the probe only. (v10 CI run 49478743459 failed on Maven Central HTTP 429, rerun cancelled.)
- **GooglePhotos v11 (root cause):** the user's pasted cookie set is *valid* — verified from the agent
  machine with the exact OkHttp build settings used by the plugin (manual `Cookie` header, Chrome/131 UA):
  `/u/0/` and `/albums` return 200 with the signed-in page (1.29 MB, WIZ_global_data + SNlM0e +
  AF_initDataCallback). On the device the same cookies through the host's shared `app` (NiceHttp)
  return the signed-out `www.google.com/photos/about/` page for every slot, and v10's echo probe
  showed the probe cookie never arriving -> the host HTTP stack loses the Cookie header.
  v11 adds `GPHttp` (plugin-owned OkHttpClient) and routes **every** Google request through it
  (bootstrap, slot probes, RPC POST, media probe); diagnostics now run `/albums` through both the own
  client and the host stack (`stackProbes`) and print a VERDICT plus a note when the host stack loses
  the cookie. `hasBatchexecute` now detects `Im6cmf` (the literal "batchexecute" never appears in the
  bootstrap HTML). Build EXIT=0, cs3 114369 B, hash bbb78fb6…, no blocked host descriptors.
