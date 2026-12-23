#!/usr/bin/env bash
# Pins every `uses: owner/repo@vN` in .github/workflows to the commit that the
# tag names now, keeping the tag as a comment (Supply-chain pin). Needs network.
# Review the diff before committing.
set -euo pipefail
cd "$(dirname "$0")/.."

for file in .github/workflows/*.yml; do
  { grep -oE 'uses: [A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+@v[0-9][0-9.]*$' "$file" || true; } |
    sort -u |
    while read -r _ ref; do
      repo=${ref%@*}
      tag=${ref#*@}
      # An annotated tag lists its commit on the `^{}` line.
      sha=$(git ls-remote "https://github.com/$repo" "refs/tags/$tag" "refs/tags/$tag^{}" |
        awk '{ last = $1 } $2 ~ /\^\{\}$/ { peeled = $1 } END { print peeled ? peeled : last }')
      [[ $sha =~ ^[0-9a-f]{40}$ ]] || { echo "error: cannot resolve $ref" >&2; exit 1; }
      sed -i "s|uses: $ref\$|uses: $repo@$sha # $tag|" "$file"
      echo "$file: $ref -> $sha"
    done
done
