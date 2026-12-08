#!/usr/bin/env bash
set -euo pipefail

script="$(cd "$(dirname "$0")" && pwd)/release.sh"
fixture=$(mktemp -d)
trap 'rm -r -- "$fixture"' EXIT
cd "$fixture"

expect_failure() {
    if "$@" >failure.log 2>&1; then
        printf 'Unexpected success: %s\n' "$*" >&2
        exit 1
    fi
}

git init -q -b main
git config user.name Fixture
git config user.email fixture@example.invalid
git config commit.gpgSign false
git config tag.gpgSign false
printf 'plugin_version=1.2.3\n' >gradle.properties
git add gradle.properties
git commit -qm initial
main=$(git rev-parse HEAD)
git update-ref refs/remotes/origin/main "$main"
git tag -a v1.2.3 -m fixture
git tag v1.2.4

export GITHUB_OUTPUT="$fixture/outputs"
export GITHUB_EVENT_NAME=push GITHUB_REF=refs/tags/v1.2.3
export GITHUB_SHA="$(git rev-parse refs/tags/v1.2.3)"
bash "$script" validate
grep -qxF "commit=$main" "$GITHUB_OUTPUT"
grep -qxF 'version=1.2.3' "$GITHUB_OUTPUT"
export GITHUB_SHA="$main"
bash "$script" validate
expect_failure env GITHUB_REF=refs/tags/v1.2.4 bash "$script" validate
expect_failure env GITHUB_REF=refs/tags/v1.2.3-rc.1 bash "$script" validate
expect_failure env GITHUB_REF=refs/tags/v01.2.3 bash "$script" validate
expect_failure env GITHUB_REF=refs/tags/v1.2.3-01 bash "$script" validate
expect_failure env GITHUB_REF=refs/heads/main bash "$script" validate
expect_failure env GITHUB_SHA=HEAD bash "$script" validate
export GITHUB_EVENT_NAME=workflow_dispatch GITHUB_REF=refs/heads/main
bash "$script" validate
expect_failure env GITHUB_REF=refs/heads/other bash "$script" validate
expect_failure bash "$script" publish 1.2.3 "$main" ./missing
printf 'plugin_version=1.2.3\nplugin_version = 9.9.9\n' >gradle.properties
expect_failure bash "$script" version
printf 'plugin_version=1.2.3+build\n' >gradle.properties
expect_failure bash "$script" version
printf 'plugin_version=1.2.3-rc.1\n' >gradle.properties
git commit -qam prerelease
pre_commit=$(git rev-parse HEAD)
git tag v1.2.3-rc.1
git update-ref refs/remotes/origin/main "$pre_commit"
env GITHUB_EVENT_NAME=push GITHUB_REF=refs/tags/v1.2.3-rc.1 GITHUB_SHA="$pre_commit" bash "$script" validate

git switch -qc unmerged
printf 'plugin_version=2.0.0\n' >gradle.properties
git commit -qam unmerged
git tag v2.0.0
expect_failure env GITHUB_EVENT_NAME=push GITHUB_REF=refs/tags/v2.0.0 GITHUB_SHA="$(git rev-parse HEAD)" bash "$script" validate
expect_failure env GITHUB_EVENT_NAME=workflow_dispatch GITHUB_REF=refs/heads/main GITHUB_SHA="$main" bash "$script" validate
git switch -q main
git switch --detach -q "$main"
printf 'PASS: tag syntax, version, main reachability, checkout identity and dry-run guard\n'

make_jar() {
    local file=$1 mc=$2 version_value=$3 commit=$4
    jq -n --arg mc "$mc" --arg core "${version_value%%-*}" \
        '{id:"autologin",entrypoint:"dev.vesly.autologin.AutoLogin",version:$core,mcVersions:[$mc]}' >zenithproxy.plugin.json
    mkdir -p META-INF
    printf 'version=%s\ncommit=%s\n' "$version_value" "$commit" >META-INF/autologin-build.properties
    zip -q "$file" zenithproxy.plugin.json META-INF/autologin-build.properties
}

mkdir -p jars/AutoLogin-1-26.3.0 jars/AutoLogin-1-1.21.11
j26=jars/AutoLogin-1-26.3.0/AutoLogin-1.2.3+26.3.0.jar
j21=jars/AutoLogin-1-1.21.11/AutoLogin-1.2.3+1.21.11.jar
make_jar "$j26" 26.3.0 1.2.3 "$main"
make_jar "$j21" 1.21.11 1.2.3 "$main"
expect_failure bash "$script" jar 1.2.4 "$main" 26.3.0 "$j26"
expect_failure bash "$script" jar 1.2.3 "$pre_commit" 26.3.0 "$j26"
expect_failure bash "$script" stage 1.2.3 "$main" jars ./wrong-attempt AutoLogin-2
bash "$script" stage 1.2.3 "$main" jars ./package AutoLogin-1
bash "$script" verify-package 1.2.3 "$main" ./package
cp -R package corrupt
printf 'tampered\n' >>corrupt/AutoLogin-1.2.3+26.3.0.jar
expect_failure bash "$script" verify-package 1.2.3 "$main" corrupt
mkdir jars/AutoLogin-1-extra
expect_failure bash "$script" stage 1.2.3 "$main" jars extra AutoLogin-1
rmdir jars/AutoLogin-1-extra
touch jars/AutoLogin-1-1.21.11/unexpected.jar
expect_failure bash "$script" stage 1.2.3 "$main" jars extra-jar AutoLogin-1
mkdir wrong
make_jar wrong/AutoLogin-1.2.3+26.3.0.jar 1.21.11 1.2.3 "$main"
expect_failure bash "$script" jar 1.2.3 "$main" 26.3.0 wrong/AutoLogin-1.2.3+26.3.0.jar
printf 'PASS: package contains exactly both expected descriptors and verified checksums\n'

# Simulate the write path without contacting GitHub or creating a release.
mkdir mock
cat >mock/gh <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
case "$*" in
    'api repos/fixture/fixture --jq .private') echo true ;;
    "api repos/fixture/fixture/git/ref/tags/$FIXTURE_TAG --jq .object") jq -n --arg sha "$FIXTURE_COMMIT" '{type:"commit",$sha}' ;;
    "api repos/fixture/fixture/compare/$FIXTURE_COMMIT...main --jq .status") echo ahead ;;
    'api --paginate repos/fixture/fixture/releases?per_page=100') jq -cs '.' records.json ;;
    "release create $FIXTURE_TAG "*)
        [[ "$*" == *'--verify-tag'* && "$*" == *'--draft'* ]]
        if [[ "$FIXTURE_TAG" == *-* ]]; then
            [[ "$*" == *'--prerelease'* ]]
        else
            [[ "$*" != *'--prerelease'* ]]
        fi
        printf 'create\n' >>writes
        cp draft.json records.json
        echo 'https://github.com/fixture/fixture/releases/tag/draft-fixture'
        ;;
    'api --method PATCH repos/fixture/fixture/releases/123 -F draft=false')
        printf 'publish\n' >>writes
        jq '.draft=false' draft.json >records.json ;;
    'api repos/fixture/fixture/releases/123') cat records.json ;;
    *) printf 'Unexpected gh call: %s\n' "$*" >&2; exit 1 ;;
esac
EOF
chmod +x mock/gh
export PATH="$fixture/mock:$PATH" GITHUB_REPOSITORY=fixture/fixture FIXTURE_COMMIT="$main" FIXTURE_TAG=v1.2.3
export GITHUB_EVENT_NAME=push GITHUB_REF="refs/tags/$FIXTURE_TAG"
mock_draft() {
    (cd "$1" && sha256sum -- ./*.jar SHA256SUMS) | jq -Rn --arg tag "$FIXTURE_TAG" --argjson pre "$2" '
        [inputs|split("  ")|{digest:("sha256:" + .[0]),name:(.[1]|ltrimstr("./")),state:"uploaded"}]
        | {id:123,draft:true,prerelease:$pre,tag_name:$tag,html_url:"https://github.com/fixture/fixture/releases/tag/draft-fixture",assets:.}' >draft.json
    : >records.json
}
mock_draft package false
bash "$script" publish 1.2.3 "$main" ./package
bash "$script" publish 1.2.3 "$main" ./package
test "$(wc -l <writes)" -eq 2
jq '.draft=false | .assets[0].digest = "sha256:bad"' draft.json >records.json
expect_failure bash "$script" publish 1.2.3 "$main" ./package
cp draft.json records.json
expect_failure bash "$script" publish 1.2.3 "$main" ./package
test "$(wc -l <writes)" -eq 2

git switch --detach -q "$pre_commit"
mkdir -p pre-jars/AutoLogin-1-26.3.0 pre-jars/AutoLogin-1-1.21.11
make_jar pre-jars/AutoLogin-1-26.3.0/AutoLogin-1.2.3-rc.1+26.3.0.jar 26.3.0 1.2.3-rc.1 "$pre_commit"
make_jar pre-jars/AutoLogin-1-1.21.11/AutoLogin-1.2.3-rc.1+1.21.11.jar 1.21.11 1.2.3-rc.1 "$pre_commit"
bash "$script" stage 1.2.3-rc.1 "$pre_commit" pre-jars pre-package AutoLogin-1
export FIXTURE_COMMIT="$pre_commit" FIXTURE_TAG=v1.2.3-rc.1
export GITHUB_REF="refs/tags/$FIXTURE_TAG"
mock_draft pre-package true
bash "$script" publish 1.2.3-rc.1 "$pre_commit" ./pre-package
test "$(wc -l <writes)" -eq 4
printf 'PASS: stable/prerelease draft staging, idempotence and refusal to overwrite (mock API)\n'
