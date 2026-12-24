#!/usr/bin/env bash
# Secret scan of everything a push would publish.
#
#   WQ_SCAN_REPO=<checkout> WQ_SCAN_RANGE=<revision or range> WQ_SCAN_SECRETS=<folder> WQ_PRIVATE_WORDS=<list> bash secret-scan.sh
#
#   WQ_SCAN_REPO      the checkout to scan; default, the one of the current folder
#   WQ_SCAN_RANGE     a range <base>..HEAD, or a bare revision: everything it reaches, the root commit included. The first push of a
#                     repository is scanned by a bare revision (HEAD): <root>..HEAD leaves the root commit out. Without it the scan reads
#                     origin/<branch>..HEAD, <branch> its first argument (default: Iron-Flow's)
#   WQ_SCAN_SECRETS   the folder of the local secret values; it lies on the machine only (default: Iron-Flow's own place)
#   WQ_PRIVATE_WORDS  the list of private words, outside every repository; it has no default
#   WQ_SCAN_CI=1      in CI, where neither of those two is: leaves both checks out, says so, and ends with "CI SCAN PASSED", never with the
#                     two words a push waits for
#   WQ_SCAN_READ      blob ids, space-separated: packed files a person read, since this machine cannot look into them
#   WQ_SCAN_BY_COMMIT=1  adds the hit count of each commit (a history audit; counts only)
#
# Exit 0: clean (or only names for review: realm role and client names, by JSON path, and account names held ONLY under *_USER or
# *_USERNAME keys, by key and file). 1: do not push. 2: a wrong call, or SCAN REFUSED: a check could not run, and that is never clean.
# Run it ALONE, read the result, and only then push.
#
# Four checks over everything a push publishes: the added lines of every commit and of the range's net diff (files git calls binary
# and what merges wrote included), the commit messages and the other headers of a commit but who made it, the names of the files, and the parts of packed files (range_lines.py, beside
# this file, reads them all):
#   1. secret-looking paths: secrets/, .env, .envrc and .env.<name> (not .env.example), keys, keystores, and the word "credentials" in a file's basename unless the file is source;
#   2. secret-looking patterns: token families, private keys, and assignments to a NAME holding token|secret|password|passwd|api_key|
#      private_key|credential in any case (env, JSON, escaped JSON), a password with punctuation included, and the password inside an
#      address (scheme://user:password@host) whatever stands before it, and a default that looks drawn in ${PASSWORD:-default};
#   3. every value held in the folder of the local secret values: of lines KEY=value and bare lines, of YAML, of JSON, of what stands beside a
#      PEM, and the key stores by their bytes, whatever the size of the file. What cannot be read there is named and the scan refuses; how many
#      values were left out (shorter than 12 characters, with a space, an address or a path of plain words) it says by count;
#   4. the private words.
# It prints counts and masked locations, never a value and never a word. A packed file this machine cannot look into is named with its
# blob: the scan says nothing about what is in it, and is not clean until a person who read it names that blob in WQ_SCAN_READ.
#
# THE CHECKER IS CHECKED FIRST: before each scan planted.py, beside this file, lets this very script read a throwaway repository with one
# planted mistake of every kind, and one without any. If it does not tell them apart it has no say: SCAN REFUSED.
# No variable leaves that test out; planted.py's own runs do, with --planted, and they never print SCAN CLEAN.
#
# A private JWK (a JSON object with a "kty" or "crv" member and a "d" member of 40+ base64url characters, a pretty-printed one and an
# escaped one inside a JSON or YAML string too) is found by its CONTENT, whatever the file is called or whatever is around it. The one
# exception: development keys a repository publishes on purpose. They are named in ONE list (DEV_KEY_LIST below, read at the end of the
# range), and a hit is excused only when the file is named there AND holds the key whose public thumbprint (RFC 7638) is named for it: no
# pattern, one file at a time. A repository without that list excuses nothing. A range that changes the list says so.
# A private key in base64 PKCS#8 (what Java's PrivateKey.getEncoded() gives) is found by its CONTENT too, in any file, test code included,
# with no excuse, and so are the bodies of PKCS#1 (RSA, DSA) and SEC1 (EC) keys without their PEM lines and any of the three in hex DER.
# Not seen, decided: a bare private scalar (in hex or base64 it looks like a digest), a key cut into pieces under 40 characters, hex with
# separators.
set -euo pipefail

# Every git below reads each commit as it was made, as a push sends it: range_lines.py, as_made.
export GIT_NO_REPLACE_OBJECTS=1 GIT_GRAFT_FILE=/dev/null GIT_SHALLOW_FILE=/dev/null
export GIT_CONFIG_PARAMETERS="${GIT_CONFIG_PARAMETERS:+$GIT_CONFIG_PARAMETERS }'core.commitgraph'='false' 'i18n.logoutputencoding'='UTF-8' 'log.showsignature'='false' 'advice.graftfiledeprecated'='false'"
# The runs planted.py makes of this scan, and nobody else, leave its own test out: a word of the call, never of the environment, which a
# shell hands on to every scan it starts.
PLANTED=""
if [[ "${1:-}" == --planted ]]; then PLANTED=1; shift; fi
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"   # range_lines.py, the reader of the range, lies beside this script
REPO="${WQ_SCAN_REPO:-$(git rev-parse --show-toplevel 2>/dev/null || true)}"
[[ -n "$REPO" && -d "$REPO" ]] || { echo "secret-scan: not inside a git checkout; set WQ_SCAN_REPO" >&2; exit 2; }
cd "$REPO"
COMMON="$(git rev-parse --path-format=absolute --git-common-dir)"
MAIN_ROOT="$(dirname "$COMMON")"
SECRETS="${WQ_SCAN_SECRETS:-$MAIN_ROOT/experiments/workqueue/secrets}"
BRANCH=${1:-roadmap-execution-plan-phase-2}
CI="${WQ_SCAN_CI:-}"
[[ -z "$CI" || "$CI" == 1 ]] || { echo "secret-scan: WQ_SCAN_CI is 1 or unset (it is '$CI')" >&2; exit 2; }
if [[ -n "${WQ_SCAN_RANGE:-}" ]]; then R=$WQ_SCAN_RANGE; else git fetch -q origin "$BRANCH"; R="origin/$BRANCH..HEAD"; fi
# A range git cannot resolve would otherwise scan an empty diff and print SCAN CLEAN.
git rev-list --count "$R" >/dev/null || { echo "secret-scan: git cannot resolve the range '$R'" >&2; exit 2; }
if [[ -z "$PLANTED" ]]; then
  python3 -I "$HERE/planted.py" "${BASH_SOURCE[0]}" || { echo; echo "SCAN REFUSED: the scan does not pass its own test on this machine; do not push"; exit 2; }
fi
echo "repo $(pwd)"
if [[ "$R" == *..* ]]; then echo "range $R: $(git rev-list --count "$R") commits, $(git diff --name-only "$R" | wc -l) files"
else echo "range $R (a bare revision, root commit included): $(git rev-list --count "$R") commits, $(git ls-tree -r --name-only "$R" | wc -l) files in its tree"; fi
if [[ -n "$CI" ]]; then echo "secret values: none in CI (WQ_SCAN_CI=1)"; else echo "secret values from $SECRETS"; fi
status=0
# The paths of a changed file that look like secret files. Every rule but two is a pattern on the whole path (secrets/, .env, .envrc,
# keys, keystores, the private keys of ssh). A file .env.<name> (.env.production, .env.local) is one too, whatever the name, but the committed
# .env.example and .env.<name>.example: they hold names, and what else stands in them the pattern and value checks read. The word "credentials" is judged on the BASENAME: a directory named
# credentials/ flags everything under it, and a file whose basename contains the word is flagged unless it is SOURCE, by an
# explicit extension list (a Java class StsS3CredentialsService.java names the concept and holds none; its CONTENT still goes
# through the pattern and value checks below). Fail closed: an unknown extension, none at all, a leading-dot name and a
# trailing dot count as data.
SOURCE_EXTENSIONS='java kt ts tsx js mjs py go sh md'
suspicious_paths() {
  local path base lower ext allowed source
  while IFS= read -r path; do
    [[ -n "$path" ]] || continue
    # here-strings, not pipes: grep -q ends a pipe early and pipefail would call that a failure
    if grep -qiE '(^|/)secrets/|\.env(rc)?$|\.key$|\.pem$|\.pk8$|\.p12$|\.pfx$|\.jks$|\.jceks$|\.keystore$|id_(rsa|dsa|ecdsa|ed25519)|(^|/)credentials/' <<<"$path"; then
      echo "$path"
      continue
    fi
    base="${path##*/}"
    lower="${base,,}"
    if [[ ( "$lower" == *.env[._~-]* || "$lower" == *.envrc[._~-]* ) && "$lower" != *.env.example && "$lower" != *.envrc.example && "$lower" != *.env.*.example ]]; then
      echo "$path"
      continue
    fi
    if [[ "$lower" == *credentials* ]]; then
      ext=""
      [[ "$lower" == ?*.* ]] && ext="${lower##*.}"
      source=0
      for allowed in $SOURCE_EXTENSIONS; do   # an exact word, never a substring of the list ("java kt" is no extension)
        [[ "$ext" == "$allowed" ]] && source=1
      done
      (( source == 1 )) || echo "$path"
    fi
  done
}
echo "== suspicious paths"
flagged="$(python3 -I "$HERE/range_lines.py" names "$R" | suspicious_paths)"
if [[ -n "$flagged" ]]; then printf '%s\n' "$flagged"; status=1; else echo none; fi
echo "== secret patterns"
# ONE pattern list (LITERAL_RULES + the assignment rule below), read over EVERY commit's own added lines AND over the net diff
# of the range. Prints the count, then masked locations (label, path:line, commit), never a matched value.
#  - per commit: a push publishes each commit of the range, so a secret added by one commit and removed by the next is NOT
#    clean (the net diff alone passed it). WQ_SCAN_BY_COMMIT=1 also prints the hit count of each commit (a history audit).
#  - the lines come from range_lines.py (hunk counts, b"\n" only, names with umlauts): one reader for this check and the private
#    words. grep answers "binary file matches" INSTEAD of the lines after a NUL.
#  - no grep at all, so a machine whose grep skips binary files cannot change the result.
pattern_rc=0
HERE="$HERE" RANGE="$R" BY_COMMIT="${WQ_SCAN_BY_COMMIT:-}" READ="${WQ_SCAN_READ:-}" python3 -I - <<'EOF' || pattern_rc=$?
import base64, collections, hashlib, itertools, json, os, re, subprocess, sys

sys.path.insert(0, os.environ["HERE"])
from range_lines import added_by_source, ends, messages, packed, printable

# A literal shape, wherever it sits. (label, regex)
LITERAL_RULES = [
    ("private key block", re.compile(r"BEGIN [A-Z ]*PRIVATE KEY")),
    ("aws access key id", re.compile(r"(?:AKIA|ASIA)(?!IOSFODNN7EXAMPLE)[0-9A-Z]{16}")),   # ASIA: a temporary one; not AWS's own documented example key
    ("github token (ghp_ gho_ ghu_ ghs_ ghr_)", re.compile(r"gh[pousr]_[A-Za-z0-9]{30,}")),
    ("github fine-grained token", re.compile(r"github_pat_[A-Za-z0-9_]{22,}")),
    ("slack token", re.compile(r"xox[bap]-|xox[a-z][-.][A-Za-z0-9-]{10,}")),
    ("google api key", re.compile(r"AIza[A-Za-z0-9_-]{35}")),
    ("gitlab token", re.compile(r"gl(?:pat|ptt|dt|rt|cbt|ft|imt|agent|soat|oas)-[A-Za-z0-9_-]{20,}")),
    ("npm token", re.compile(r"npm_[A-Za-z0-9]{36}")),
    ("vault token", re.compile(r"hv[sbr]\.(?=[a-z_-]*[A-Z0-9])(?![A-Za-z0-9_-]*[Ee]xample)[A-Za-z0-9_-]{24,}")),   # 24 characters of chance are never all small letters
    ("stripe live key", re.compile(r"(?:sk|rk)_live_[A-Za-z0-9]{16,}")),
    ("signing key", re.compile(r"signkey-[a-z]+-[0-9a-f]{20,}")),
]

# The assignment rule: a NAME holding one of these words in ANY case, then = or :, then a value of 16+ characters. The NAME may be
# quoted ("NAME": "v") with the backslashes of JSON inside a JSON string (\"NAME\": \"v\"), and so may the value.
KEYWORD = re.compile(r"token|secret|password|passwd|api[_-]?key|private[_-]?key|credential", re.I)
NAME_CHARS = frozenset("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-")
VALUE = re.compile(r"[A-Za-z0-9+/_-]{16,}")
# A password with punctuation breaks off for VALUE before it is long enough. It is read to its closing quote, or without one to the next blank,
# and is a hit from 12 characters on, with a letter, a digit and one of PUNCTUATION. Without a quote only outside source code, where such a run
# is an expression. Not a hit is what stands for a value, and only when it is the WHOLE value (a password may hold ***, ://, {{, ${ or $( itself):
# closed references (${..}, $(..), {{..}}, joined by nothing or one of - _ . : /), $NAME, @@NAME@@, <..>, a pattern (^..$ with a class in it), the
# version range of a package, the lines of a stack that end in a lambda. By its START a value is out that is masked (***), an address or a call
# (a.b(..). An address with a password in it (user:password@host) is a hit, whatever its host is called. Test code is left out as for VALUE.
# What a password must look like to pass all the same: SKILL.md, step 4, and test_the_shapes_of_a_password_that_still_pass.
# Measured on 2026-12-30: no false alarm over this tree.
PUNCTUATION = frozenset("!@#$%^&*~?")
UNQUOTED = re.compile(r"[^\s\"'`]+")
REFERENCE = (r"(?:\\*\$\$?\\*\{[^{}]*(?:\{[^{}]*\}[^{}]*)*\}|\\*\$\$?\\*\([^()]*(?:\([^()]*\)[^()]*)*\)|\{\{[^{}]*\}\})")      # one level may stand inside
REFERENCES = re.compile(rf"{REFERENCE}(?:[-_.:/]?{REFERENCE})*")
STANDS_FOR_A_VALUE = re.compile(
    r"\*\*\*.*|[a-z][\w$]*(?:\.[\w$]+)+\(.*|<[^<>]*>|\$[A-Za-z_]\w*"
    r"|\^(?=.*(?:\[[^\]]+\]|\\[dws])).*\$|\\?\$\\[{(]\(\[[\w-]+\][+*]\)?"                                          # patterns; the second reads a reference
    r"|[~^]\d{1,5}\.\d{1,5}\.\d{1,5}(?:-[a-z]+(?:[.-](?:[a-z]+|\d{1,14}))*)?"                                      # ^1.2.3-alpha-20260101010101
    r"|\d+(?:->(?:[A-Za-z_]\w*\.)*[A-Za-z_]\w*(?::\d+)?)*->lambda\$\w+\$\d+(?::\d+)?(?:->(?:[A-Za-z_]\w*\.)*[A-Za-z_]\w*(?::\d+)?)*")
ADDRESS = re.compile(rf"(?:[a-z][a-z0-9+.:-]*|{REFERENCE})://")
PASSWORD_IN_ADDRESS = re.compile(r"[^/:@?#]*:(?!\d{1,5}[/?#])(.+)@")      # after the ://; digits and then a / are a port
SOURCE_CODE = re.compile(r"\.(java|kt|kts|scala|groovy|[cm]?[jt]sx?|py|go|rs|rb|cs|c|h|cpp)$", re.I)
# A name that goes on past the keyword with one of these words is ABOUT a secret (TOKEN_FILE, secretName, PASSWORD_URL), not the
# secret. SECRET_KEY, SECRET_ID, TOKEN_VALUE are not in the list: they hold the secret.
NOT_THE_SECRET_SUFFIX = ("file", "path", "url", "uri", "type", "name", "prefix", "ref", "env", "var", "dir", "mount", "source",
                         "hash", "ttl", "expir", "polic", "endpoint", "provider", "claim", "header", "field", "count", "length",
                         "size", "param", "issuer", "audience", "scope", "mode", "enabled", "kind", "label", "version", "format",
                         "template", "service", "manager", "store", "cache", "location", "mapping")
# A value that stands for a secret instead of being one (the <...>, ${VAR} and [REDACTED] forms never reach VALUE: they do not start
# with a value character).
PLACEHOLDER_WORDS = ("change-me", "changeme", "change_me", "replace-me", "replace_me", "redact", "example", "placeholder",
                     "dummy", "sample", "your-", "your_", "xxxx")
# The strict rule: these four, in lowercase, the name ENDING there, no quote between the name and the separator. They are hits with or
# without a digit in the value; every other name needs a digit in the value (see below).
LEGACY_NAMES = ("password", "passwd", "secret", "token")
# A code reference that has the strict rule's shape without being an assignment: `token:DeclareNftCollection` (a contract's
# prefix, a colon, an UpperCamel function name) and the key pattern `token:nftrole:*`. Only the TIGHT form is one - the name,
# ':' and the value with no quote or space between them (`token: value` is YAML, `token:"v"` and `token=v` are assignments) - and only
# letters in capitalised words (a digit, a hyphen, a lower-case-only or upper-case-only run is a value; so is one that a base64 '='
# pads), or a value that goes on with ':*'. The same words closed by a ')' are a name inside a parenthesis or a call
# (`reads as token=DeclareNftCollection)`), never a line of a config file; unquoted, so it is no string literal.
CODE_IDENTIFIER = re.compile(r"(?:[A-Z][a-z]+){2,}")
# Test code and fixtures hold made-up credentials by design, so the rule for every other name skips them. Not skipped there: the literal
# shapes above (a ghp_/AKIA value is a leak wherever it sits), the strict lowercase rule, and the check of the local secret values below.
TEST_PATH = re.compile(r"(^|/)(tests?|__tests__|fixtures?|testdata|test-data)/|(^|/)(test_[^/]+\.py|[^/]+_test\.py|conftest\.py)$"
                       r"|\.(spec|test)\.[cm]?[jt]sx?$|(Tests?|IT)\.(java|kt)$|-vectors?\.json$")


# A private JWK by its content. The members of a private key are named in RFC 7517: "d" is the private part (an EC or OKP
# key's 43+ base64url characters, an RSA key's 340+). A "d" member that long, beside a "kty" or "crv" member in the SAME file's added
# text, is a private JWK; the backslashes of a JSON string holding one are allowed. The text of one file's added lines is judged
# together, so a pretty-printed key (one member a line) is found as well as a one-line key.
JWK_PRIVATE_MEMBER = re.compile(r'\\*"d\\*"\s*:\s*\\*"([A-Za-z0-9_-]{40,})')
JWK_KEY_MEMBER = re.compile(r'\\*"(?:kty|crv)\\*"\s*:')
DEV_KEY_LIST = "iron-enterprise/iron-auth/src/main/resources/de/dappit/iron/production/published-dev-keys.json"
_THUMBPRINT_MEMBERS = {"EC": ("crv", "kty", "x", "y"), "OKP": ("crv", "kty", "x"), "RSA": ("e", "kty", "n")}


def jwk_thumbprint(jwk):
    """RFC 7638: the SHA-256 of the key's PUBLIC members in their canonical form; None when the object is no key we can name."""
    members = _THUMBPRINT_MEMBERS.get(jwk.get("kty")) if isinstance(jwk, dict) else None
    if not members or any(not isinstance(jwk.get(m), str) for m in members):
        return None
    canonical = json.dumps({m: jwk[m] for m in members}, separators=(",", ":"), sort_keys=True)
    return base64.urlsafe_b64encode(hashlib.sha256(canonical.encode()).digest()).rstrip(b"=").decode()


def named_development_keys(rng):
    """{file: thumbprint} of the published development keys, from the list as it stands at the end of the range; {} when it is
    missing or unreadable (nothing is excused then: fail closed)."""
    end = rng.split("..")[-1] or "HEAD"
    shown = subprocess.run(["git", "show", f"{end}:{DEV_KEY_LIST}"], capture_output=True)
    if shown.returncode != 0:
        return {}
    try:
        return {k["seedFile"]: k["thumbprint"] for k in json.loads(shown.stdout)["keys"]}
    except (ValueError, KeyError, TypeError):
        return {}


def private_jwk_hits(path, added, development_keys):
    """(line number, excused path) per private JWK in the added lines of one file: excused is the path when the file is a named
    development key's file and holds exactly that key, else None (a hit). `added` is [(line number, text)] of the file."""
    text = "\n".join(t for _, t in added)
    if not JWK_KEY_MEMBER.search(text):
        return
    members = [(n, m) for n, t in added for m in JWK_PRIVATE_MEMBER.finditer(t)]
    if not members:
        return
    if path in development_keys:
        try:
            held = jwk_thumbprint(json.loads(text))
        except ValueError:
            held = None
        if held is not None and held == development_keys[path]:
            yield members[0][0], path
            return
    for n, _ in members:
        yield n, None


# A private key in base64 PKCS#8 (RFC 5208, RFC 5958: what Java's PrivateKey.getEncoded() and `openssl pkcs8 -topk8
# -outform DER` give) by its CONTENT, wherever it sits (test code too) and whatever it is called. Every place where a run of 40+ base64 characters (either
# alphabet) can begin a DER SEQUENCE ('M', then A-P) is decoded and read as the head of a PrivateKeyInfo: a SEQUENCE, the version
# INTEGER 0 or 1, the algorithm's SEQUENCE holding its OID, then the key's OCTET STRING. A public key (no version), a certificate, a
# signature or a hash never begins that way. The bodies of PKCS#1 and SEC1 keys and the hex forms: the next block, with what stays unseen.
DER_SEQUENCE_START = re.compile(r"(?=(M[A-P][A-Za-z0-9+/_-]{38,126}))")


def der_length(der, i):
    """(the DER length that starts at der[i], the index after it); (None, i) when none stands there."""
    if i >= len(der):
        return None, i
    if der[i] < 0x80:
        return der[i], i + 1
    n = der[i] & 0x7F
    if not 1 <= n <= 3 or i + 1 + n > len(der):
        return None, i
    return int.from_bytes(der[i + 1:i + 1 + n], "big"), i + 1 + n


def private_key_info(der):
    """SEQUENCE { INTEGER 0 or 1, SEQUENCE { OBJECT IDENTIFIER ... }, OCTET STRING ... }: the head of a PrivateKeyInfo."""
    if der[:1] != b"\x30":
        return False
    outer, i = der_length(der, 1)
    if outer is None or der[i:i + 3] not in (b"\x02\x01\x00", b"\x02\x01\x01") or der[i + 3:i + 4] != b"\x30":
        return False
    algorithm, j = der_length(der, i + 4)
    return algorithm is not None and der[j:j + 1] == b"\x06" and der[j + algorithm:j + algorithm + 1] == b"\x04"


# The same keys without their PKCS#8 wrapping, and any of the three in hex. A PKCS#1 RSAPrivateKey (RFC 8017, the body of a
# PEM "RSA PRIVATE KEY"; OpenSSL's DSA key begins the same way) is a SEQUENCE, the version INTEGER 0 or 1, then the modulus (or the
# prime p): an INTEGER of 64 bytes or more. A SEC1 ECPrivateKey (RFC 5915, the body of an "EC PRIVATE KEY") is a SEQUENCE, the version
# INTEGER 1, then the private scalar: an OCTET STRING of 14 to 72 bytes (secp112r1 up to sect571). Both are read wherever the PKCS#8
# head is; a public key, a certificate and a signature begin with neither (an RSAPublicKey's first INTEGER is its modulus, a
# signature's is r). All three heads are read in hex too, wherever a run of 40 or more hex digits (either case) begins with 30, a DER
# SEQUENCE. Not seen, decided: a private scalar on its own, in hex or in base64 (32 bytes of a key and the 32 bytes of a SHA-256 look
# the same, so no rule on content tells them apart, and the published ISO/IEC 18013-5 Annex D example stands beside a digest); a key cut
# into pieces shorter than 40 characters (a split is its writer's choice, and who splits a key on purpose gets past every reader of
# content: what stops that is that a test makes its key in its run); hex with separators.
HEX_DER_START = re.compile(r"(?=(30[0-9A-Fa-f]{38,254}))")


def rsa_private_key(der):
    """SEQUENCE { INTEGER 0 or 1, INTEGER of 64+ bytes ... }: the head of a PKCS#1 RSAPrivateKey (and of OpenSSL's DSA key)."""
    if der[:1] != b"\x30":
        return False
    outer, i = der_length(der, 1)
    if outer is None or der[i:i + 3] not in (b"\x02\x01\x00", b"\x02\x01\x01") or der[i + 3:i + 4] != b"\x02":
        return False
    modulus, _ = der_length(der, i + 4)
    return modulus is not None and modulus >= 64


def ec_private_key(der):
    """SEQUENCE { INTEGER 1, OCTET STRING of 14 to 72 bytes ... }: the head of a SEC1 ECPrivateKey."""
    if der[:1] != b"\x30":
        return False
    outer, i = der_length(der, 1)
    if outer is None or der[i:i + 4] != b"\x02\x01\x01\x04":
        return False
    scalar, _ = der_length(der, i + 4)
    return scalar is not None and 14 <= scalar <= 72


def any_private_key(der):
    return private_key_info(der) or rsa_private_key(der) or ec_private_key(der)


def from_base64(run):
    run = run.replace("-", "+").replace("_", "/")
    return base64.b64decode(run[:len(run) // 4 * 4])


def from_hex(run):
    return bytes.fromhex(run[:len(run) // 2 * 2])


def der_in(text, start, decode, head):
    """Whether a run that `start` finds in `text`, decoded, begins with `head`."""
    return any(head(decode(m.group(1))) for m in start.finditer(text))


def pkcs8_private_key_in(text):
    return der_in(text, DER_SEQUENCE_START, from_base64, private_key_info)


def skip_quote(line, i):
    while i < len(line) and line[i] == "\\":
        i += 1
    if i < len(line) and line[i] in "\"'":
        i += 1
    return i


def stands_for_a_secret(value):
    low = value.lower()
    if any(word in low for word in PLACEHOLDER_WORDS):
        return True
    if value.startswith("/") or ("/" in value and re.fullmatch(r"[a-z0-9_./-]+", value)):   # a file path or a Vault path
        return True
    return bool(re.fullmatch(r"[A-Z][A-Z0-9]*(_[A-Z0-9]+)+", value))                        # the NAME of an environment variable


def password_with_punctuation(line, value_at, k, path):
    """Whether a password that VALUE cannot read stands at k; value_at is where its quote does, or k when it has none."""
    if TEST_PATH.search(path):
        return False
    quote = line[k - 1] if k > value_at and line[k - 1] in "\"'" else "`" if line[k:k + 1] == "`" else ""
    if not quote and SOURCE_CODE.search(path):
        return False
    k += quote == "`"
    end = line.find(quote, k) if quote else -1
    reference = REFERENCES.match(line, k, end if end >= 0 else len(line))      # it may hold a blank: ${NAME:?must be set}
    if quote:
        rest = line[reference.end() if reference else k:end if end >= 0 else len(line)].rstrip("\\")
    else:
        run = UNQUOTED.match(line, reference.end() if reference else k)
        rest = run.group().rstrip(",;.)") if run else ""
    if reference and not rest:
        return False
    value = (re.sub(r"\s", "", reference.group()) if reference else "") + rest
    if len(value) < 12 or re.search(r"\s", value) or PUNCTUATION.isdisjoint(value) or not any(c.isdigit() for c in value) or not any(c.isalpha() for c in value):
        return False
    address = ADDRESS.match(value)
    if address:
        inside = PASSWORD_IN_ADDRESS.match(value, address.end())
        return bool(inside) and not stands_for_a_value(inside.group(1))
    return not stands_for_a_value(value)


def stands_for_a_value(value):
    return bool(REFERENCES.fullmatch(value) or STANDS_FOR_A_VALUE.fullmatch(value) or stands_for_a_secret(value) or stands_for_a_secret(value.strip("@%$(){}")))


# The password inside an address, scheme://user:password@host, whatever name stands before it, or none: DATABASE_URL, SPRING_R2DBC_URL and
# a curl line name no secret. It is read from its colon to the last @ before the path begins (a password with a / in it: to the first @ behind
# that), references first, so what stands in ${..} ends nothing. Not a hit is what stands for a value as a whole (as above; also {name}, [..],
# %(name)s and a word of ADDRESS_WORDS), fewer than 4 characters, and an account whose short password is its own name (a development default). Test
# code makes up its addresses: there it takes 16 characters with a letter and a digit. Measured on 2026-12-30: SKILL.md, step 4.
ADDRESS_START = re.compile(r"(?<=[A-Za-z0-9})])://([^\s\"'`]{1,1000})")
ADDRESS_WORDS = frozenset(("password", "passwd", "pass", "pwd", "passwort", "secret", "token", "credential", "credentials", "port", "none", "null", "redacted", "masked", "hidden"))
NAMED_PLACE = re.compile(r"\{[^{}]*\}|\[[^\[\]]*\]|%\([\w.-]+\)s|@@[\w.-]+@@|\$[A-Za-z_]\w*|\.{3,}|…|\*+|[xX]+")
HOST_FIRST = re.compile(r"\[[0-9A-Fa-f:.]+\]|[^:/?#@]*:\d{1,5}(?:,|$)")                                                          # [::1]:5432, h1:5432,h2:5432


def password_in_an_address(text, path):
    """Whether a password stands in one of the addresses of the line."""
    if "://" not in text or "@" not in text:
        return False
    at = text.find("://")
    while at >= 0:
        start = ADDRESS_START.match(text, at)
        at = text.find("://", at + 3)
        if not start or "@" not in start[1]:
            continue
        run = re.sub(REFERENCE, "\0", start[1])      # one character for a reference: neither its : nor its @ or / is one of the address
        authority = re.match(r"[^/?#]*", run).group()
        user, colon, rest = run.partition(":")
        if not colon or re.search(r"[@/?#]", user):
            continue
        if "@" in authority:
            password = authority[len(user) + 1:].rpartition("@")[0]
        else:      # an @ behind the first /: the / may stand in the password, or the address is host:port/path@version
            password = rest.partition("@")[0]
            before = re.match(r"[^/?#]*", password).group()
            if HOST_FIRST.match(authority) or not before.strip("\0") or "://" in password or not mixed(password, 8):
                continue
        if not password.strip("\0-_.:/") or len(password) < 4 or (TEST_PATH.search(path) and not mixed(password, 16)):
            continue
        plain = password.strip("[](){}<>").lower()
        if plain in ADDRESS_WORDS or NAMED_PLACE.fullmatch(password) or stands_for_a_value(password):
            continue
        if password == user and not mixed(password, 12):
            continue
        return True
    return False


# The default a reference falls back to, ${NAME:-default}, ${NAME-default} or Spring's ${name:default}, where the name in it or the one the
# reference is given to says secret. Only a default that looks drawn is a hit: 8 characters without a blank, a letter and a digit, and nothing that
# stands for a value. Defaults without a digit (dev-only-password) pass. Test code is left out as for VALUE. The one exception: development
# defaults named in ONE list (DEFAULTS_LIST below, read at the end of the range), each with its file, and excused in that file only. A
# repository without that list excuses nothing, and a list that cannot be read is refused (2), never taken for an empty one.
DEFAULT = re.compile(r"\$(?=\{(?:(\w+):-|([A-Z_][A-Z0-9_]*)-|([A-Z_][A-Z0-9_]*|[A-Za-z_][\w-]*(?:\.[\w-]+)+):(?![-?+=]))((?:[^{}\s]|\{[^{}\s]*\})*)\})")      # ${vault:a#b} is a place in a store
GIVEN_TO = re.compile(r"([\w.-]*)[\"'\\]*\s*[:=]\s*[\"'\\]*$")
DEFAULTS_LIST = "scripts/security/development-defaults.json"


def named_development_defaults(rng):
    """{(file, SHA-256 of the default)} of the development defaults, from the list as it stands at the end of the range; empty when there is none."""
    end = rng.split("..")[-1] or "HEAD"
    if not subprocess.run(["git", "ls-tree", "--full-tree", end, "--", DEFAULTS_LIST], capture_output=True, check=True).stdout:
        return frozenset()
    shown = subprocess.run(["git", "cat-file", "blob", f"{end}:{DEFAULTS_LIST}"], capture_output=True)
    try:
        named = json.loads(shown.stdout)["defaults"] if shown.returncode == 0 else None
        if isinstance(named, list) and all(set(one) == {"file", "sha256"} and isinstance(one["file"], str) and one["file"]
                                           and re.fullmatch("[0-9a-f]{64}", one["sha256"]) for one in named):
            return frozenset((one["file"], one["sha256"]) for one in named)
    except (ValueError, KeyError, TypeError):
        pass      # no value of the list is printed: only its name, below
    raise ValueError(f"{DEFAULTS_LIST} is no list of development defaults (defaults: [{{file, sha256}}])")


def names_a_secret(name):
    return any(not name[m.end():].lstrip("_.-").lower().startswith(NOT_THE_SECRET_SUFFIX) for m in KEYWORD.finditer(name))


def default_password(text, path, named=frozenset(), excused=None):
    """Whether a reference of the line falls back to a password that looks drawn. A default `named` for this file is none; its file goes into `excused`."""
    if "${" not in text or TEST_PATH.search(path):
        return False
    for m in DEFAULT.finditer(text):
        given = GIVEN_TO.search(text, max(0, m.start() - 200), m.start())
        if not names_a_secret(m[1] or m[2] or m[3]) and not (given and names_a_secret(given[1])):
            continue
        value = m[4].strip("\"'\\")
        if not mixed(value, 8) or ADDRESS.match(value) or stands_for_a_value(value):
            continue
        if (path, hashlib.sha256(value.encode("utf-8", "replace")).hexdigest()) not in named:
            return True
        if excused is not None:
            excused.add(path)
    return False


def mixed(value, n):
    return len(value) >= n and any(c.isdigit() for c in value) and any(c.isalpha() for c in value)


def assignment_hits(line, path):
    seen = set()
    for m in KEYWORD.finditer(line):
        end = m.end()
        j = end
        while j < len(line) and j - end < 64 and line[j] in NAME_CHARS:
            j += 1
        if line[end:j].lstrip("_.-").lower().startswith(NOT_THE_SECRET_SUFFIX):
            continue
        k = skip_quote(line, j)
        closing_quote = k != j
        while k < len(line) and line[k] in " \t":
            k += 1
        if k >= len(line) or line[k] not in ":=":
            continue
        if line[k] == "=" and line[k + 1:k + 2] == "=":   # a comparison
            continue
        tight = line[k] == ":" and k == j                  # token:Value - no quote or space before the ':'
        k += 1
        if line[k - 1] == ":" and line[k:k + 1] == "=":   # :=
            k += 1
            tight = False
        after_sep = k
        while k < len(line) and line[k] in " \t":
            k += 1
        value_at = k
        k = skip_quote(line, k)
        quoted = k != value_at
        tight = tight and not quoted and value_at == after_sep   # ... and none after it
        if k in seen:
            continue
        if password_with_punctuation(line, value_at, k, path):
            seen.add(k)
            yield "secret-looking assignment"
            continue
        v = VALUE.match(line, k)
        if not v:
            continue
        value = v.group()
        has_digit = any(c.isdigit() for c in value)
        following = line[v.end():v.end() + 1]
        if following == "(" or (following == "." and not has_digit) or stands_for_a_secret(value):
            continue   # a call (getToken(..)), an identifier chain (Foo.class, a.b()), a placeholder, a path
        legacy = m.group() in LEGACY_NAMES and j == end and not closing_quote
        if legacy and not quoted and following != "=" and (
                (CODE_IDENTIFIER.fullmatch(value) and (tight or following == ")")) or (tight and line[v.end():v.end() + 2] == ":*")):
            continue   # a contract function or a key pattern (token:DeclareNftCollection, token:nftrole:*), an identifier closing a ')'
        if not legacy and (TEST_PATH.search(path) or not has_digit):
            continue   # test data, or a code identifier or plain word: a random secret of 16+ characters nearly always carries a digit
        seen.add(k)
        yield "secret-looking assignment"


def line_hits(text, path, named=frozenset(), excused=None):
    for label, rx in LITERAL_RULES:
        if rx.search(text):
            yield label
    if pkcs8_private_key_in(text):
        yield "private key (PKCS#8 in base64)"
    if der_in(text, DER_SEQUENCE_START, from_base64, rsa_private_key):
        yield "private key (PKCS#1 in base64)"
    if der_in(text, DER_SEQUENCE_START, from_base64, ec_private_key):
        yield "private key (SEC1 in base64)"
    if der_in(text, HEX_DER_START, from_hex, any_private_key):
        yield "private key (DER in hex)"
    if password_in_an_address(text, path):
        yield "password in an address"
    if default_password(text, path, named, excused):
        yield "default password of a reference"
    yield from assignment_hits(text, path)


def main():
    rng, by_commit = os.environ["RANGE"], bool(os.environ.get("BY_COMMIT"))
    per_commit = collections.Counter()
    found = {}   # (path, digest of the line, label) -> where: a line seen twice counts once
    development_keys = named_development_keys(rng)
    development_defaults, excused_defaults = named_development_defaults(rng), set()
    excused = set()   # the files of the published development keys that this range adds or changes, as named
    closed = {}      # packed files nobody can look into here: (path, blob) -> why
    read = set(os.environ["READ"].split())      # the blobs of such files a person read, named in WQ_SCAN_READ
    end = rng.split("..")[-1] or "HEAD"

    def inside():      # a part of a packed file is judged like a file of its own
        for commit, path, name, lineno, text in packed(rng):
            if name is None:
                blob = subprocess.run(["git", "rev-parse", f"{commit or end}:{path}"], capture_output=True, text=True, check=True).stdout.strip()
                closed[(path, blob)] = text
            else:
                yield commit, f"{path}!{name}", lineno, text

    said = ((commit, "the commit message", n, text) for commit, all in messages(rng) for n, text in enumerate(all.split("\n"), 1))
    for stream in (*added_by_source(rng), inside(), said):
        for (commit, path), part in itertools.groupby(stream, key=lambda t: t[:2]):      # one file's added lines are judged together
            lines = [(lineno, text) for _, _, lineno, text in part]
            for lineno, text in lines:
                for label in line_hits(text, path, development_defaults, excused_defaults):
                    digest = hashlib.sha256(text.encode("utf-8", "replace")).hexdigest()
                    found.setdefault((path, digest, label), (label, path, lineno, commit))
                    if commit:
                        per_commit[commit] += 1
            for lineno, excused_path in private_jwk_hits(path, lines, development_keys):
                if excused_path:
                    excused.add(excused_path)
                    continue
                digest = hashlib.sha256("\n".join(t for _, t in lines).encode("utf-8", "replace")).hexdigest()
                found.setdefault((path, digest, "private JWK"), ("private JWK", path, lineno, commit))
                if commit:
                    per_commit[commit] += 1
    print(len(found))
    for (path, blob), why in sorted(closed.items()):
        if blob in read:
            print(f"   read by a person (WQ_SCAN_READ names blob {blob}): {printable(path)} ({why})")
        else:
            print(f"   NOT LOOKED INTO, read it yourself: {printable(path)} ({why}); once read, name its blob {blob} in WQ_SCAN_READ")
    for blob in sorted(read - {b for _, b in closed}):
        print(f"   WQ_SCAN_READ names {blob}: no packed file of this range that the scan could not read has it")
    for label, path, lineno, commit in sorted(found.values(), key=lambda t: (t[1], t[2]))[:50]:
        print(f"   {label}: {printable(path)}:{lineno}" + (f" (commit {commit[:12]})" if commit else " (net diff of the range)"))
    if len(found) > 50:
        print(f"   ... and {len(found) - 50} more")
    for path in sorted(excused):
        print(f"   published development key (named in the list, thumbprint matches; not a hit): {printable(path)}")
    for path in sorted(excused_defaults):
        print(f"   development default (named in the list with its file; not a hit): {printable(path)}")
    for of, one in (("published development keys", DEV_KEY_LIST), ("development defaults", DEFAULTS_LIST)):
        if subprocess.run(["git", "diff", "--name-only", *ends(rng), "--", one], capture_output=True, text=True, check=True).stdout.strip():
            print(f"   NOTE the range changes the list of {of} ({one}): judge each entry by hand")
    if by_commit:
        scanned = subprocess.run(["git", "rev-list", "--count", rng], capture_output=True, text=True, check=True)
        print(f"== {scanned.stdout.strip()} commits scanned, {len(per_commit)} with hits (counts only)")
        for commit, n in sorted(per_commit.items()):
            print(f"   commit {commit[:12]}: {n}")
    sys.exit(1 if found or any(blob not in read for _, blob in closed) else 0)


try:
    main()
except Exception as e:   # a scan that could not run is refused (2), never clean
    print(f"pattern check failed: {type(e).__name__}: {e}", file=sys.stderr)
    sys.exit(2)
EOF
if (( pattern_rc == 2 )); then echo; echo "SCAN REFUSED: the pattern check did not run; do not push"; exit 2; fi
(( pattern_rc == 0 )) || status=1
echo "== local secret values"
values_rc=0
if [[ -n "$CI" ]]; then echo "local secret values not checked here (WQ_SCAN_CI=1): they lie on the machine only; its pre-push hook checks them"; else
HERE="$HERE" RANGE="$R" SECRETS_DIR="$SECRETS" python3 -I - <<'EOF' || values_rc=$?
import base64, json, os, pathlib, re, sys, urllib.parse

sys.path.insert(0, os.environ["HERE"])
from range_lines import OPENS, added, kind, messages, names, packed, parts, printable

root = pathlib.Path(os.environ["SECRETS_DIR"])
src = {}       # value -> the files that hold it
keys_of = {}   # value -> {(its key, or None for a bare line, file name, whether a key: value reader named it)}
left_out = {"shorter than 12 characters": set(), "with a space": set(), "an address or a path of plain words": set(), "a ${reference}": set()}
unread = {}    # file -> why nobody could read it here

# How a value gets here: every line as it stands (KEY=value or a bare value), "key: value" of YAML, every string and number of JSON, and the first
# line of a PEM body. What a file is, its bytes say and never its name or its size. A packed file is opened; a file of bytes (a key store) is
# compared by its longest line, read as range_lines.py reads one. A file or a folder nobody can read here is named, and the scan is refused.
PEM = re.compile(r"-----BEGIN [^-\n]+-----(.*?)(?:-----END [^-\n]+-----|\Z)", re.S)
PEM_LINE = re.compile(r"[A-Za-z0-9+/=]{32,}")
KEY_IS_VALUE = re.compile(r"\s*(?:export\s+)?[A-Za-z_][\w.-]*\s*=\s*[^=\s]")
YAML_LINE = re.compile(r"""\s*(?:-\s+)*(["']?)([^\s"':#{}\[\],-][^"':#{}\[\],]{0,199})\1\s*:\s+(\S.*)$""")
YAML_ITEM = re.compile(r"\s*(?:-\s+)+(\S.*)$")
PAIR = re.compile(r"""(?<![\w.-])(["']?)([\w.-]{1,64})\1\s*:(\s*"(?:[^"\\]|\\.)*"|\s*'(?:[^']|'')*'|(?:(?<=["']:)|\s)\s*[^\s,{}\[\]"']+)""")
NAME_AND_VALUE = re.compile(r"\s*([\w.-]{1,64}):(?!//)(\S+)\s*$")      # user:password, a line of its own
PASSWORD_IN_ADDRESS = re.compile(r"://[^/\s:@]*:([^/\s@]+)@")
# A key that says its value is a secret. Under any other key plain words and a UUID are config: counted for review, like the names of a realm.
SECRET_KEY = re.compile(r"token|secret|pass|pwd|key|credential|auth|bearer|cookie|session|private|salt|hash|seed|pin|value|code", re.I)


def plain_words(text):
    """Words, not chance: each piece between the separators is words (one of them may be a single letter) with at most four digits after them."""
    pieces = [re.fullmatch(r"([A-Za-z]*)\d{0,4}", p) for p in re.split(r"[-_.:/?&=#,*+@ ]+", text)]
    if not all(pieces) or not any(len(p[1]) > 2 for p in pieces):
        return False
    return all(sum(len(w) == 1 for w in re.findall(r"[A-Z]?[a-z]+|[A-Z]+(?![a-z])", p[1])) < 2 for p in pieces)


UUID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")


class Pairs(list):
    """The members of a JSON object as they stand: a name that stands there twice keeps both values."""


def take(value, key, file, named=False):
    value = value.strip()
    for one in PASSWORD_IN_ADDRESS.findall(value):
        take(one, "password", file, named)
    if named and re.fullmatch(r"\$\{[\w.-]+\}", value):
        left_out["a ${reference}"].add(value)
    elif len(value) < 12:
        left_out["shorter than 12 characters"].add(value)
    elif " " in value:
        left_out["with a space"].add(value)
    elif value.startswith(("http://", "https://", "/")) and all(len(p) < 12 or plain_words(p) for p in re.split(r"[/?&=#@]+", value)):
        left_out["an address or a path of plain words"].add(value)
    else:
        src.setdefault(value, set()).add(file)
        keys_of.setdefault(value, set()).add((key, os.path.basename(file), named))


def take_json(node, key, file):
    if isinstance(node, Pairs):
        for name, below in node:
            if not plain_words(name):
                take(name, None, file)      # a list of tokens is often an object with the token as the name
            take_json(below, name, file)
    elif isinstance(node, list):
        for below in node:
            take_json(below, key, file)
    elif isinstance(node, str):
        take_scalar(node, key, file)      # a number too: as_json reads it as it is written


def take_scalar(text, key, file):
    if as_json(text, key, file):
        return
    if "\n" in text or "-----BEGIN" in text:
        read_text(text, file)
    else:
        take(text, key, file, named=key is not None)


def as_json(text, key, file):
    """Whether the text is a JSON object or list; its values are taken then."""
    if text.strip()[:1] not in ("{", "["):
        return False
    try:
        node = json.loads(text, object_pairs_hook=Pairs, parse_float=str, parse_int=str)
    except ValueError:
        return False
    take_json(node, key, file)
    return True


def unquoted(text):
    if len(text) > 1 and text[0] == text[-1] == '"':
        try:
            return json.loads(text)
        except ValueError:
            return text[1:-1]
    return text[1:-1].replace("''", "'") if len(text) > 1 and text[0] == text[-1] == "'" else text


def take_line(line, file):
    value = (line.split("=", 1)[1] if "=" in line else line).strip().strip('",').strip("'")
    take(value, line.split("=", 1)[0].strip().removeprefix("export ").strip() if "=" in line else None, file)
    if "=" in line and not KEY_IS_VALUE.match(line):
        take(line.strip().strip('",').strip("'"), None, file)      # a bare value that ends in the = of base64, or holds one
    if "=" in line and " #" in value:
        take(value.split(" #", 1)[0].strip().strip("\"'"), line.split("=", 1)[0].strip().removeprefix("export ").strip(), file)
    as_json(value, None, file)
    for m, key in ((YAML_LINE.match(line), 2), (YAML_ITEM.match(line), None), (NAME_AND_VALUE.match(line), 1)):
        if m:
            for text in {m[m.re.groups], re.split(r"\s#", m[m.re.groups])[0]}:
                take_scalar(unquoted(text.strip().removesuffix(",")), key and m[key].strip(), file)
    for _, key, text in PAIR.findall(line):
        take_scalar(unquoted(text.strip()), key, file)


def read_text(text, file):
    def body(m):
        for line in re.split(r"(?:\\+[rn]|\s)+", m[1]):
            if PEM_LINE.fullmatch(line):
                take(line, None, file)
                break
        return "\n"
    as_json(text, None, file)
    for line in PEM.sub(body, text).replace("\0", "\n").splitlines():
        take_line(line, file)


def read_bytes(data, file):
    k = kind(data)
    if k is not None and k not in OPENS:
        unread[file] = f"no reader for this kind: {k}"
    elif k is not None:
        for name, body, why in parts(data, k):
            if why is not None:
                unread[file] = why
            elif kind(body) in (None, "tar"):      # a packed part is opened in its turn
                read_plain(body, file)
    if k is None or k == "tar":
        read_plain(data, file)


def one_der(data):
    """Whether the bytes are one DER SEQUENCE and nothing else: a .p12, a key or a certificate without its PEM."""
    if data[:2] == b"\x30\x80":      # its length is not said, two zeros end it
        return data[-2:] == b"\0\0"
    n = data[1] & 0x7F if len(data) > 6 and data[0] == 0x30 else 9
    return n < 5 and (n + 2 + int.from_bytes(data[2:2 + n], "big") if data[1] > 0x80 else 2 + n) == len(data)


def read_plain(data, file):
    wide = [data[at::2].count(0) * 10 > len(data[at::2]) * 9 for at in (0, 1)] if len(data) > 1 else [False, False]
    if data[:2] in (b"\xff\xfe", b"\xfe\xff"):
        read_text(data.decode("utf-16", "replace"), file)
    elif wide[0] != wide[1]:      # UTF-16 without its mark
        read_text(data.decode("utf-16-be" if wide[0] else "utf-16-le", "replace"), file)
    elif one_der(data) or data[:4] in (b"\xfe\xed\xfe\xed", b"\xce\xce\xce\xce"):
        read_key_store(data, file)
    elif sum(data.count(c) for c in range(32) if c not in b"\0\t\n\r\f\x1b") * 50 > len(data):
        if len(data) <= 1024:      # a key as its bare bytes
            read_key_store(data, file)
        else:
            unread[file] = "bytes of no kind this check knows"
    else:
        try:
            read_text(data.decode("utf-8-sig"), file)
        except UnicodeDecodeError:
            for errors in ("ignore", "replace"):
                read_text(data.decode("utf-8", errors), file)
            read_text(data.decode("latin-1"), file)


def read_key_store(data, file):
    """Bytes: their longest line as range_lines.py reads one, and 48 bytes from the middle in base64, where a line of 64 or of 76 begins."""
    lines = [line.decode("utf-8", "replace").replace("\0", "") for line in data.split(b"\n")]
    at = len(data) // 2 // 912 * 912
    middle = data[at:at + min(48, (len(data) - at) // 3 * 3)]
    marks = [m for m in (max(lines, key=lambda line: len(line.replace("\ufffd", ""))), base64.b64encode(middle).decode(),
                         base64.urlsafe_b64encode(middle).decode()) if len(m.replace("\ufffd", "")) >= 12]
    if len(marks) < 3:
        unread[file] = "bytes without a line that could be compared"
    for mark in marks:
        src.setdefault(mark, set()).add(file)
        keys_of.setdefault(mark, set()).add((None, os.path.basename(file), False))


def read_folder():
    def closed(error):
        unread[os.path.relpath(error.filename, root)] = f"it does not open: {type(error).__name__}"
    seen = set()
    for folder, below, files in os.walk(root, onerror=closed, followlinks=True):
        if os.path.realpath(folder) in seen:      # a link back to a folder that was read
            below.clear()
            continue
        seen.add(os.path.realpath(folder))
        for name in files:
            path = os.path.join(folder, name)
            shown = os.path.relpath(path, root)
            if not os.path.isfile(path):
                unread[shown] = "no file one can read (a link to nothing, a socket or a pipe)"
                continue
            try:
                with open(path, "rb") as f:
                    data = f.read()
            except OSError as e:
                closed(OSError(e.errno, "", path))
                continue
            read_bytes(data, shown)


def forms(value):
    """The value as a file may write it: as it is, inside a string of JSON, in an address, and with the $ of a Compose file doubled."""
    return {value, json.dumps(value)[1:-1], json.dumps(value, ensure_ascii=False)[1:-1], urllib.parse.quote(value, safe=""), value.replace("$", "$$")}


def published(rng):
    """Every text the push carries out: lines, parts of packed files, names, messages. A secret that one commit adds and the next removes is published."""
    yield from (text for _, _, _, text in added(rng))
    yield from (text for _, _, name, _, text in packed(rng) if name is not None)
    yield from (path for _, path in names(rng))
    yield from (text for _, text in messages(rng))


def main():
    if root.is_dir():
        read_folder()
    if unread:
        print(f"SCAN REFUSED: {len(unread)} file(s) of the local secret values cannot be read here, so their values were not compared:")
        for file, why in sorted(unread.items()):
            print(f"   {printable(file)}: {why}")
        return 2
    if not src:
        # FAIL CLOSED: a value check over no values passes vacuously.
        print(f"SCAN REFUSED: 0 secret values to compare under {root} ({'empty' if root.is_dir() else 'missing'}). "
              "Set WQ_SCAN_SECRETS to the folder that holds them on this machine "
              "and run it again.")
        return 2
    looked_for = {form: value for value in src for form in forms(value)}
    hits, part, size = set(), [], 0

    def look():
        text = "\n".join(part)
        hits.update(value for form, value in looked_for.items() if value not in hits and form in text)
        part.clear()

    for text in published(os.environ["RANGE"]):      # in portions: a range with pictures in it is large
        part.append(text)
        size += len(text)
        if size > 8_000_000:
            look()
            size = 0
    look()
    # A realm file's role and client NAMES are config, not secrets: name where each sits, for review. Not one that stands under the key of a
    # secret as well: it is somebody's password then.
    secret_too = {v for v in hits if any(k is not None and named and SECRET_KEY.search(k) for k, _, named in keys_of[v])}
    realm_names = set()
    realm = root / "realm-rendered.json"
    if realm.exists():
        def walk(node, path):
            if isinstance(node, dict):
                for k, v in node.items(): walk(v, f"{path}.{k}")
            elif isinstance(node, list):
                for i, v in enumerate(node): walk(v, f"{path}[{i}]")
            elif isinstance(node, str) and node in hits - secret_too and re.search(r"\.(name|realmRoles\[\d+\]|clientId)$", path):
                realm_names.add(node); print(f"   realm name (not a secret) {node!r} at {path}")
        walk(json.loads(realm.read_text()), "realm")
    # An account NAME (a role a compose healthcheck or a design names) is config too, but only when EVERY place the value is
    # held is a user key: the same value under any other key (a password), on a bare line or in a PEM stays a secret. So are plain words and a
    # UUID when every place is a key of YAML or JSON that names no secret.
    USER_KEY = re.compile(r"(^|_)(USER|USERNAME)$")
    env_names, config = set(), {}
    for v in sorted(hits - realm_names):
        held = keys_of[v]
        if all(k is not None and USER_KEY.search(k) for k, _, _ in held):
            env_names.add(v)
            for k, name in sorted({(k, name) for k, name, _ in held}):
                print(f"   env name (not a secret) {k} in {name}")
        elif (plain_words(v) or UUID.fullmatch(v)) and all(named and not SECRET_KEY.search(k) for k, _, named in held):
            for at in {(k, name) for k, name, _ in held}:
                config.setdefault(at, set()).add(v)
    for (k, name), values in sorted(config.items()):
        print(f"   config (not a secret): {len(values)} value(s) of plain words or a UUID under the key {printable(k)} in {name}")
    real = hits - realm_names - env_names - set().union(*config.values())
    print(f"{len(src)} values checked: {len(real)} secret value(s) in added lines")
    print("   left out of the comparison: " + ", ".join(f"{len(values)} {what}" for what, values in left_out.items()))
    for v in sorted(real):
        print("   ", sorted(src[v]), f"{v[:3]}…({len(v)} chars)")
    return 1 if real else 0


try:
    sys.exit(main())
except Exception as e:   # a check that could not run is refused (2), never clean; its message may hold a value
    print(f"value check failed: {type(e).__name__}", file=sys.stderr)
    sys.exit(2)
EOF
fi
if (( values_rc == 2 )); then echo; echo "SCAN REFUSED — the value check did not run; do not push"; exit 2; fi
(( values_rc == 0 )) || status=1
# The private words. They live in ONE list outside every repository, in a folder with no repository above it, and WQ_PRIVATE_WORDS names
# it: this file has no default and never prints the list's place, so whoever runs the scan outside CI passes it. The check never prints
# a word: it names the file and line, the commit, or a masked file name. Read is everything the range carries out: the added lines of
# every commit and of the net diff (what was written while merging), the commit messages, and the names of the changed files, pictures
# and empty files included. No list named, a list that is missing, a list inside a worktree, or a list that holds nothing: refused like a
# check that did not run.
echo "== private words"
words_rc=0
if [[ -n "$CI" ]]; then echo "private words not checked here (WQ_SCAN_CI=1): the list lies on the machine only; its pre-push hook checks them"; else
HERE="$HERE" RANGE="$R" LIST="${WQ_PRIVATE_WORDS:-}" python3 -I - <<'EOF' || words_rc=$?
import itertools, os, pathlib, re, subprocess, sys

sys.path.insert(0, os.environ["HERE"])
from range_lines import added, messages, names, packed, printable

named = os.environ["LIST"]
lst = pathlib.Path(named)
rng = os.environ["RANGE"]


def main():   # no message names the list's place: an output can land in a log, and a log in a commit
    if not named:
        print("SCAN REFUSED: WQ_PRIVATE_WORDS names no list. The private words lie on the machine only: name the list in "
              "WQ_PRIVATE_WORDS and run again (a CI run says WQ_SCAN_CI=1 instead).")
        return 2
    if not lst.is_file():
        print("SCAN REFUSED: the list WQ_PRIVATE_WORDS names is missing; a check over no words proves nothing.")
        return 2
    inside = subprocess.run(["git", "-C", str(lst.parent), "rev-parse", "--is-inside-work-tree"], capture_output=True, text=True)
    if inside.returncode == 0 and inside.stdout.strip() == "true":
        print("SCAN REFUSED: the private-words list WQ_PRIVATE_WORDS names lies inside a git worktree; a commit or a push of that "
              "repository would carry the words out. Move it to a folder with no repository above it and run again.")
        return 2
    words = [l.strip() for l in lst.read_text(encoding="utf-8", errors="ignore").splitlines()]
    words = [w for w in words if w and not w.startswith("#")]
    if not words:
        print("SCAN REFUSED: the private-words list WQ_PRIVATE_WORDS names is there and holds nothing; a check over no words proves nothing.")
        return 2
    rx = re.compile("|".join(re.escape(w) for w in sorted(set(words), key=len, reverse=True)), re.I)
    mask = lambda text: printable(rx.sub("***", text))
    at = lambda commit: f"commit {commit[:12]}" if commit else "net diff of the range"
    found = [f"{at(c)}: a private word in the commit message" for c, text in messages(rng) if rx.search(text)]
    seen = set()   # the net diff repeats what the commits carry: one place, one line
    for c, path in names(rng):
        if rx.search(path) and (path, None) not in seen:
            seen.add((path, None))
            found.append(f"{at(c)}: a private word in the file name {mask(path)}")
    inside = ((c, f"{path}!{name}", lineno, text) for c, path, name, lineno, text in packed(rng) if name is not None)
    for c, path, lineno, text in itertools.chain(added(rng), inside):
        if rx.search(text) and (path, text) not in seen:
            seen.add((path, text))
            found.append(f"{mask(path)}:{lineno} ({at(c)})")
    print(f"{len(words)} private words checked over the range: {len(found)} place(s)")
    for f in found[:50]:
        print(f"   {f}")
    if len(found) > 50:
        print(f"   ... and {len(found) - 50} more")
    return 1 if found else 0


try:
    sys.exit(main())
except Exception as e:   # a check that could not run is refused (2), never clean; its message may name the list's place
    print(f"private-words check failed: {type(e).__name__}", file=sys.stderr)
    sys.exit(2)
EOF
fi
if (( words_rc == 2 )); then echo; echo "SCAN REFUSED — the private-words check did not run; do not push"; exit 2; fi
(( words_rc == 0 )) || status=1
# A planted run never says the two words a push waits for.
if [[ -n "$PLANTED" ]]; then echo "PLANTED RUN: $status"; exit $status; fi
if [[ -n "$CI" ]]; then echo; [[ $status == 0 ]] && echo "CI SCAN PASSED" || echo "CI SCAN FOUND SOMETHING"; exit $status; fi
echo; [[ $status == 0 ]] && echo "SCAN CLEAN" || echo "SCAN FOUND SOMETHING — do not push"
exit $status
