#!/usr/bin/env bash
set -euo pipefail
shopt -s nullglob dotglob

export LC_ALL=C
readonly number='0|[1-9][0-9]*'
readonly pre_id="($number|[0-9]*[A-Za-z-][0-9A-Za-z-]*)"
readonly release_version="^($number)\.($number)\.($number)(-$pre_id(\.$pre_id)*)?$"
readonly sha_pattern='^[0-9a-f]{40}$'
readonly mc_versions=(1.21.11 26.3.0)

fail() { printf 'release: %s\n' "$*" >&2; exit 1; }

version() {
    local -a fields
    mapfile -t fields < <(grep -E '^[[:space:]]*plugin_version([[:space:]:=]|$)' gradle.properties || true)
    [[ ${#fields[@]} == 1 && ${fields[0]} == plugin_version=* ]] || fail 'expected one plugin_version setting in gradle.properties'
    local value=${fields[0]#plugin_version=}
    [[ "$value" =~ $release_version ]] || fail 'plugin_version must be X.Y.Z or X.Y.Z-prerelease'
    printf '%s\n' "$value"
}

validate() {
    local expected version_value tag commit
    expected=${GITHUB_SHA:?}
    [[ "$expected" =~ $sha_pattern ]] || fail 'invalid event SHA'
    commit=$(git rev-parse --verify "${expected}^{commit}")
    [[ $(git rev-parse HEAD) == "$commit" ]] || fail 'checkout does not match event SHA'
    version_value=$(version)
    case "${GITHUB_EVENT_NAME:?}" in
        push)
            tag=${GITHUB_REF:?}
            [[ "$tag" == refs/tags/v* && "${tag#refs/tags/v}" =~ $release_version ]] || fail 'expected a vX.Y.Z or vX.Y.Z-prerelease tag'
            [[ "$tag" == "refs/tags/v$version_value" ]] || fail 'tag does not match plugin_version'
            [[ $(git rev-parse --verify "${tag}^{commit}") == "$commit" ]] || fail 'tag does not match checked-out commit'
            ;;
        workflow_dispatch)
            [[ ${GITHUB_REF:?} == refs/heads/main ]] || fail 'dispatch the dry-run on main'
            ;;
        *) fail 'unsupported release event' ;;
    esac
    git merge-base --is-ancestor "$commit" refs/remotes/origin/main || fail 'commit is not reachable from main'
    printf 'version=%s\ncommit=%s\n' "$version_value" "$commit" >> "${GITHUB_OUTPUT:?}"
    printf 'Validated version %s at %s for %s\n' "$version_value" "$commit" "$GITHUB_EVENT_NAME"
}

jar_name() { printf 'AutoLogin-%s+%s.jar\n' "$1" "$2"; }

verify_jar() {
    local version_value=$1 commit=$2 mc=$3 file=$4
    [[ -f "$file" && ! -L "$file" && ${file##*/} == "$(jar_name "$version_value" "$mc")" ]] || fail "missing expected JAR for $mc"
    unzip -p "$file" zenithproxy.plugin.json | jq -es --arg version "${version_value%%-*}" --arg mc "$mc" '
        length == 1 and (.[0] | .id == "autologin" and .entrypoint == "dev.vesly.autologin.AutoLogin"
            and .version == $version and .mcVersions == [$mc])' >/dev/null || fail "JAR descriptor does not match $version_value / $mc"
    unzip -p "$file" META-INF/autologin-build.properties \
        | cmp -s - <(printf 'version=%s\ncommit=%s\n' "$version_value" "$commit") \
        || fail "JAR build metadata does not match $version_value / $commit"
}

manifest() {
    local mc
    for mc in "${mc_versions[@]}"; do sha256sum -- "$(jar_name "$1" "$mc")"; done
}

verify_package() (
    local version_value=$1 commit=$2 package=$3 mc
    local -a assets=("$package"/*)
    [[ ${#assets[@]} == 3 && -f "$package/SHA256SUMS" && ! -L "$package/SHA256SUMS" ]] || fail 'expected exactly two JARs and SHA256SUMS'
    cd "$package"
    for mc in "${mc_versions[@]}"; do verify_jar "$version_value" "$commit" "$mc" "$(jar_name "$version_value" "$mc")"; done
    manifest "$version_value" | cmp -s SHA256SUMS - || fail 'SHA256SUMS does not match the expected JARs'
    sha256sum --check --strict SHA256SUMS
)

stage() {
    local version_value=$1 commit=$2 downloaded=$3 output=$4 prefix=$5 mc source name
    local -a artifacts=("$downloaded"/*)
    [[ ${#artifacts[@]} == ${#mc_versions[@]} ]] || fail 'expected exactly two JVM artifacts from this run'
    mkdir "$output"
    for mc in "${mc_versions[@]}"; do
        source="$downloaded/$prefix-$mc"
        name=$(jar_name "$version_value" "$mc")
        local -a contents=("$source"/*)
        [[ -d "$source" && ! -L "$source" && ${#contents[@]} == 1 && -f "$source/$name" && ! -L "$source/$name" ]] \
            || fail "expected just $name in $prefix-$mc"
        cp -- "$source/$name" "$output/$name"
    done
    (cd "$output" && manifest "$version_value" > SHA256SUMS)
    verify_package "$version_value" "$commit" "$output"
}

verify_remote_tag() {
    local tag=$1 commit=$2 object type sha depth
    object=$(gh api "repos/$GITHUB_REPOSITORY/git/ref/tags/$tag" --jq .object)
    for ((depth = 0; depth < 8; depth++)); do
        type=$(jq -er .type <<< "$object")
        sha=$(jq -er .sha <<< "$object")
        [[ "$sha" =~ $sha_pattern ]] || fail 'invalid remote tag object'
        case "$type" in
            commit) [[ "$sha" == "$commit" ]] || fail 'remote tag moved after validation'; return ;;
            tag) object=$(gh api "repos/$GITHUB_REPOSITORY/git/tags/$sha" --jq .object) ;;
            *) fail 'remote tag does not point to a commit' ;;
        esac
    done
    fail 'remote tag nesting exceeds limit'
}

find_releases() {
    gh api --paginate "repos/$GITHUB_REPOSITORY/releases?per_page=100" \
        | jq -cs --arg tag "$1" '[.[][] | select(.tag_name == $tag)]'
}

verify_assets() {
    local record=$1 expected=$2 actual
    actual=$(jq -er '
        .assets | if length == 3 and all(.[]; .state == "uploaded" and (.digest | type) == "string")
        then .[] | "\(.digest)  \(.name)" else error("expected three uploaded assets with SHA-256 digests") end
        ' <<< "$record" | LC_ALL=C sort)
    [[ "$actual" == "$expected" ]] || fail 'remote release assets differ; refusing to overwrite'
}

publish() {
    local version_value=$1 commit=$2 package=$3 tag="v$1" existing count status expected url id record
    local prerelease=false
    local -a flags=()
    if [[ "$version_value" == *-* ]]; then
        prerelease=true
        flags+=(--prerelease)
    fi
    [[ ${GITHUB_EVENT_NAME:-} == push && ${GITHUB_REF:-} == "refs/tags/$tag" ]] || fail 'publishing is only permitted for a matching tag push'
    [[ "$version_value" == "$(version)" && "$commit" =~ $sha_pattern && $(git rev-parse HEAD) == "$commit" ]] || fail 'publish checkout does not match validation'
    verify_package "$version_value" "$commit" "$package"
    [[ $(gh api "repos/$GITHUB_REPOSITORY" --jq .private) == true ]] || fail 'release repository must remain private'
    verify_remote_tag "$tag" "$commit"
    status=$(gh api "repos/$GITHUB_REPOSITORY/compare/$commit...main" --jq .status)
    [[ "$status" == ahead || "$status" == identical ]] || fail 'commit is no longer reachable from main'
    expected=$( (cd "$package" && { manifest "$version_value"; sha256sum SHA256SUMS; }) | sed 's/^/sha256:/' | LC_ALL=C sort )

    existing=$(find_releases "$tag")
    count=$(jq length <<< "$existing")
    if [[ "$count" != 0 ]]; then
        [[ "$count" == 1 ]] && jq -e --argjson pre "$prerelease" '.[0] | .draft == false and .prerelease == $pre' <<< "$existing" >/dev/null \
            || fail 'existing draft, wrong release type, or multiple releases; review them manually'
        verify_assets "$(jq -c '.[0]' <<< "$existing")" "$expected"
        printf 'Existing release %s matches the staged assets; no changes made.\n' "$tag"
        return
    fi

    url=$(gh release create "$tag" "$package"/*.jar "$package/SHA256SUMS" -R "$GITHUB_REPOSITORY" \
        --verify-tag --target "$commit" --draft --title "AutoLogin $tag" --generate-notes "${flags[@]}")
    existing=$(find_releases "$tag")
    id=$(jq -er --arg url "$url" --argjson pre "$prerelease" 'if length == 1 and .[0].html_url == $url and .[0].draft == true
        and .[0].prerelease == $pre then .[0].id else error("the new draft is not unique or has the wrong release type") end' <<< "$existing")
    [[ "$id" =~ ^[0-9]+$ ]] || fail 'invalid draft release ID'
    verify_assets "$(jq -c '.[0]' <<< "$existing")" "$expected"
    verify_remote_tag "$tag" "$commit"
    gh api --method PATCH "repos/$GITHUB_REPOSITORY/releases/$id" -F draft=false >/dev/null
    record=$(gh api "repos/$GITHUB_REPOSITORY/releases/$id")
    jq -e --arg tag "$tag" --argjson pre "$prerelease" '.tag_name == $tag and .draft == false and .prerelease == $pre' <<< "$record" >/dev/null
    verify_assets "$record" "$expected"
    verify_remote_tag "$tag" "$commit"
    printf 'Published %s\n' "$(jq -r .html_url <<< "$record")"
}

case "${1:-}" in
    version) version ;;
    validate) validate ;;
    jar) verify_jar "$2" "$3" "$4" "$5" ;;
    stage) stage "$2" "$3" "$4" "$5" "$6" ;;
    verify-package) verify_package "$2" "$3" "$4" ;;
    publish) publish "$2" "$3" "$4" ;;
    *) fail 'expected version, validate, jar, stage, verify-package, or publish' ;;
esac
