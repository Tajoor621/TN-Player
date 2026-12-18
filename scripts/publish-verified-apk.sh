#!/usr/bin/env bash
# Run only after source, native, APK and device validation jobs for this exact revision succeeded.
set -euo pipefail
revision="${GITHUB_SHA:?Missing source revision}"
test "$(git rev-parse HEAD)" = "$revision"
git fetch origin main
test "$(git rev-parse origin/main)" = "$revision" || { echo 'Main advanced; refusing to publish a stale APK'; exit 1; }
python3 scripts/package-pages.py
(cd _site/downloads && sha256sum -c SHA256SUMS.txt)
# Keep a permanent direct download independent of Pages deployment delays.
version="$(python3 -c 'import json; print(json.load(open("_site/build-info.json"))["version"])')"
tag="v${version}-${revision:0:7}"
if ! gh release view "$tag" >/dev/null 2>&1; then
  if ! gh release create "$tag" _site/downloads/* --target "$revision" --prerelease \
    --title "TN-Player $version · verified Android test build" \
    --notes "Built from $revision. Source checks, APK assembly, Android API 28 and API 34 debug device tests passed. This is a debug-signed test APK (not the optimized release). Android may require a matching signing certificate for upgrades. The corresponding native decoder sources and APK checksum are included."; then
    echo "::warning::Could not create GitHub Release; continuing with Pages publication."
  fi
fi
mkdir -p downloads
cp _site/downloads/* downloads/
cp _site/build-info.json build-info.json
cp _site/index.html index.html
touch .nojekyll
python3 scripts/check-site.py
git add downloads build-info.json .nojekyll index.html
if ! git diff --cached --quiet; then
  git -c user.name='github-actions[bot]' -c user.email='41898282+github-actions[bot]@users.noreply.github.com' commit -m "Publish validated TN-Player APK from $revision [skip ci]"
  git push origin HEAD:main
fi
gh api --method POST "repos/$GITHUB_REPOSITORY/pages/builds"
python3 scripts/verify-pages.py "https://tajoor621.github.io/TN-Player/" "$revision"
