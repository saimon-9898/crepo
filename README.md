# 📺 crepo

**Short Code** = **crepo**

## ❗ Disclaimer

**All extensions are intended for users aged 18 and above.**

## Official CloudStream Repository

[CloudStream](https://github.com/recloudstream/cloudstream)

## Official CloudStream Wiki

[Wiki](https://cloudstream.miraheze.org)

## 💾 Installation

1. **[cloudstream/pre-release](https://github.com/recloudstream/cloudstream/releases/tag/pre-release)** *Download the latest APK.*
2. **On the device where CloudStream is installed** *[click to install automatically](https://kraptor123.github.io/redirect/?r=cloudstreamrepo://raw.githubusercontent.com/saimon-9898/crepo/refs/heads/master/repo.json)*

Or add this repository manually in CloudStream → **Settings → Extensions → Add repository**:

```
https://raw.githubusercontent.com/saimon-9898/crepo/refs/heads/master/repo.json
```

## 🏗️ How this repo works

This is a **CloudStream extension repository**. The root [`repo.json`](repo.json) points CloudStream at a generated `plugins.json` on the `builds` branch.

- Every plugin lives in its own top-level directory (e.g. `PornHub/`) with a `build.gradle.kts` and `src/main/kotlin/...`.
- Pushing to `master` triggers [`.github/workflows/build.yml`](.github/workflows/build.yml), which runs `./gradlew make makePluginsJson`, collects every `*.cs3` package, writes `plugins.json`, and pushes them to the `builds` branch.
- New plugins can be scaffolded with `python new.py <Name>` (template: `__Temel`); `_ortak` holds shared Kotlin sources.

### Build locally

```bash
# Android SDK + JDK 17 required
./gradlew make makePluginsJson          # build all plugins -> build/plugins.json + **/build/*.cs3
./gradlew :PornHub:make                 # build a single plugin -> PornHub/build/PornHub.cs3
./gradlew derle                         # build only plugins with status = 1
```

---

<a href="https://github.com/saimon-9898/crepo/graphs/contributors?selectedMetric=additions" target="_blank">
  <img src="https://contrib.rocks/image?repo=saimon-9898/crepo" />
</a>
