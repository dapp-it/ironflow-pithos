"""Does the secret scan find what it looks for, here and now? The checker is checked first.

    python3 -I planted.py <secret-scan.sh>

Builds a throwaway repository with one planted mistake of every kind and one range without any, and lets the script read both with the
git, the python and the settings of this machine. Exit 0: it found every planted one and nothing in the clean range. 1: it did not, and
which. It proves the machine, not only the rules: a grep that skips binary files, or a git that shows no line of them, would let the
scan answer "clean".

Every planted value is put together while this runs, so none of them stands in this file."""
import base64
import gzip
import hashlib
import io
import os
import subprocess
import sys
import tempfile
import zipfile


def made(seed, n):
    return hashlib.sha256(seed.encode()).hexdigest()[:n]


KEY, TOKEN, VALUE, WORD = "AK" + "IA" + "QWERTYUIOPASDFGH", "gh" + "p_" + "A" * 35 + "7", "v" + made("planted value", 24), "zq" + made("planted word", 8)
def token(head, n):
    """A token of a family: its head, then n letters and digits. The heads stand here in pieces, and the scan's own text holds none of them whole."""
    return head + (made(head, 63).upper() + made(head + "2", 63))[:n - 1] + "7"


# label of the family -> a token of it, beside no name that would say what it is
TOKENS = {"aws": ("aws access key id", token("AS" + "IA", 16).upper()), "google": ("google api key", token("AI" + "za", 35)),
          "gitlab": ("gitlab token", token("gl" + "pat-", 20)), "npm": ("npm token", token("np" + "m_", 36)),
          "slack-e": ("slack token", token("xo" + "xe-", 24)), "slack-s": ("slack token", token("xo" + "xs-", 24)),
          "slack-r": ("slack token", token("xo" + "xr-", 24)), "vault-s": ("vault token", token("hv" + "s.", 28)),
          "vault-b": ("vault token", token("hv" + "b.", 60)), "stripe": ("stripe live key", token("sk" + "_live_", 24)),
          "stripe-r": ("stripe live key", token("rk" + "_live_", 24))}
PASSWORDS = {"bang": "Kq" + "!" + made("bang", 9) + "Z7", "dollar": "$" + "9x$" + made("dollar", 9) + "Q", "at": "r7@" + made("at", 8) + "#W"}
STORE = b"\x30\x82\x06\xa4" + hashlib.shake_256(b"planted store").digest(1700)      # a key store: bytes, no text
HELD = {name: "w" + made(name, 23) for name in ("values.yaml", "keys.json", "beside-a-pem.txt", "large.env")}
HELD["padded.txt"] = base64.b64encode(hashlib.sha256(b"padded").digest()).decode()      # ends in =, as `openssl rand -base64 32` gives it
# file of the folder of the local secret values -> what is in it; each holds one value that must be compared
FOLDER = {"planted.env": f"PLANTED={VALUE}\n", "values.yaml": f"db:\n  password: '{HELD['values.yaml']}'   # the owner's\n",
          "keys.json": '{\n  "client": {\n    "secret": "' + HELD["keys.json"] + '"\n  }\n}\n',
          "beside-a-pem.txt": f"-----BEGIN CERT" + "IFICATE-----\n" + base64.b64encode(STORE[:96]).decode()[:64] + "\n-----END CERT"
                              + f"IFICATE-----\nPIN={HELD['beside-a-pem.txt']}\n",
          "large.env": "# filler\n" * 30_000 + f"LARGE={HELD['large.env']}\n", "padded.txt": HELD["padded.txt"] + "\n", "store.p12": STORE}
D = base64.urlsafe_b64encode(hashlib.sha256(b"planted key").digest()).rstrip(b"=").decode()
# An Ed25519 private key in base64 PKCS#8, as Java's PrivateKey.getEncoded() gives it: its 32 key bytes are drawn anew each run.
P8 = base64.b64encode(bytes.fromhex("302e020100300506032b657004220420") + os.urandom(32)).decode()
# The bodies of a PEM "RSA PRIVATE KEY" (PKCS#1) and "EC PRIVATE KEY" (SEC1) without their lines, and a key in hex DER. The heads
# stand here in pieces shorter than the scan reads; the key bytes are drawn anew each run.
P1 = base64.b64encode(bytes.fromhex("308204a4" "020100" "02820101" "00") + os.urandom(1190)).decode()
EC = base64.b64encode(bytes.fromhex("3077" "020101" "0420") + os.urandom(32) + bytes.fromhex("a00a0608" "2a8648ce" "3d030107") + os.urandom(70)).decode()
HEX = (bytes.fromhex("302e0201" "00300506" "032b6570" "04220420") + os.urandom(32)).hex()


def zipped(data, name="inside.txt"):
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr(name, data)
    return out.getvalue()


# name of the file -> (what is in it, what the scan must say)
PLANTED = {
    "plain.txt": (f"one\n{KEY}\n".encode(), "aws access key id: plain.txt:2"),
    "nul.bin": (b"a\0b\n" + TOKEN.encode() + b"\n", "github token (ghp_ gho_ ghu_ ghs_ ghr_): nul.bin:2"),
    "wide.txt": (KEY.encode("utf-16"), "aws access key id: wide.txt:1"),
    "marked.lock": (f"{KEY}\n".encode(), "aws access key id: marked.lock:1"),
    "packed.zip": (zipped(KEY), "aws access key id: packed.zip!inside.txt:1"),
    "packed.gz": (gzip.compress(TOKEN.encode()), "github token (ghp_ gho_ ghu_ ghs_ ghr_): packed.gz!:1"),
    "sheet.xlsm": (zipped(KEY, "cell.txt"), "aws access key id: sheet.xlsm!cell.txt:1"),      # a packed file is known by its bytes
    "box.bin": (zipped(gzip.compress(TOKEN.encode()), "inner.dat"), "github token (ghp_ gho_ ghu_ ghs_ ghr_): box.bin!inner.dat!:1"),
    "shut.dat": (b"7z\xbc\xaf\x27\x1c\0\x04", "NOT LOOKED INTO, read it yourself: shut.dat (no reader for this kind: 7z); once read, name its blob"),
    "note.txt": (b'{"kty":"EC","d":"' + D.encode() + b'"}\n', "private JWK: note.txt:1"),
    # a constant whose value stands on the line after its name
    "KeyTest.java": (f'    private static final String TEST_PRIVATE_KEY_PKCS8 =\n            \"{P8}\";\n'.encode(),
                     "private key (PKCS#8 in base64): KeyTest.java:2"),
    "rsa.txt": (f"{P1}\n".encode(), "private key (PKCS#1 in base64): rsa.txt:1"),
    "ec.yaml": (f"signing:\n  key: {EC}\n".encode(), "private key (SEC1 in base64): ec.yaml:2"),
    "HexKey.java": (f'    static final byte[] KEY = HexFormat.of().parseHex("{HEX}");\n'.encode(), "private key (DER in hex): HexKey.java:1"),
    **{f"curl-{name}.log": (f"> Authorization: Bearer {value}\n".encode(), f"{label}: curl-{name}.log:1") for name, (label, value) in TOKENS.items()},
    **{f"{name}.env.txt": (f"DB_PASSWORD={value}\n".encode(), f"secret-looking assignment: {name}.env.txt:1") for name, value in PASSWORDS.items()},
    # an address with a password in it, behind a name that names no secret
    "address.yml": (("DATABASE_URL: postgres:" + f"//app:{made('address', 9)}@db.invalid/app\n").encode(), "password in an address: address.yml:1"),
    "default.yml": (("DB_PASSWORD: ${DB_PASSWORD" + f":-{made('default', 9)}7a}}\n").encode(), "default password of a reference: default.yml:1"),
    "store.p12": (b"x", "store.p12"),
    **{name: (b"x\n", f"\n{name}\n") for name in (".env.production", "id_ed25519", "id_ecdsa", "store.pfx", "app.keystore")},
    "value.bin": (b"\0\n" + VALUE.encode() + b"\n", f"{len(FOLDER)} secret value(s)"),
    **{f"held-{name}.txt": (f"see {value} here\n".encode(), f"['{name}'] ") for name, value in HELD.items()},
    "copy.bin": (STORE, "['store.p12'] "),
    "word.txt": (f"a {WORD} in a line\n".encode(), "word.txt:1 (commit"),
    f"{WORD}.png": (b"\x89PNG\0", "a private word in the file name ***.png"),
}
ALSO = ["aws access key id: the commit message:3", "a private word in the commit message"]


def main(script):
    with tempfile.TemporaryDirectory() as t:
        repo, secrets, words = os.path.join(t, "repo"), os.path.join(t, "secrets"), os.path.join(t, "words.txt")
        os.makedirs(secrets)

        def git(*args):
            subprocess.run(["git", "-C", repo, "-c", "user.name=planted", "-c", "user.email=planted@example.invalid", "-c", "commit.gpgsign=false",
                            "-c", "core.hooksPath=/dev/null", "-c", "core.autocrlf=false", *args], check=True, capture_output=True)

        def put(name, data):
            with open(os.path.join(repo, name), "wb") as f:
                f.write(data)

        for name, held in FOLDER.items():
            with open(os.path.join(secrets, name), "wb") as f:
                f.write(held if isinstance(held, bytes) else held.encode())
        with open(words, "w") as f:
            f.write(WORD + "\n")
        subprocess.run(["git", "init", "-q", repo], check=True, capture_output=True)
        put("a.txt", b"hello\n")
        put(".gitattributes", b"*.lock -diff\n")
        git("add", "-A")
        git("commit", "-q", "-m", "start")
        git("tag", "start")
        put("a.txt", b"hello\na harmless line\n")
        put("b.bin", b"\0\x01 nothing here\n")
        put("c.zip", zipped("nothing here"))
        put(".env.example", b"PASSWORD=\nAPI_TOKEN=\n")
        git("add", "-A")
        git("commit", "-q", "-m", "clean")
        git("tag", "clean")
        for name, (data, _) in PLANTED.items():
            put(name, data)
        git("add", "-A")
        git("commit", "-q", "-m", f"planted\n\n{KEY} {WORD}")
        git("rm", "-q", *PLANTED)      # gone again: only who reads every commit sees them
        git("commit", "-q", "-m", "gone")
        git("replace", "HEAD~1", "clean")      # git shows another commit here than a push sends: every plant is behind it

        def scan(rng):
            env = {k: v for k, v in os.environ.items() if not k.startswith("WQ_")}
            env.update(WQ_SCAN_REPO=repo, WQ_SCAN_RANGE=rng, WQ_SCAN_SECRETS=secrets, WQ_PRIVATE_WORDS=words)
            return subprocess.run(["bash", os.path.abspath(script), "--planted"], capture_output=True, text=True, errors="replace", env=env, cwd=t)

        dirty, clean = scan("clean..HEAD"), scan("start..clean")
        with open(os.path.join(secrets, "shut.7z"), "wb") as f:      # nobody reads this one here
            f.write(b"7z\xbc\xaf\x27\x1c\0\x04")
        shut = scan("start..clean")
    missed = [says for says in (*(says for _, says in PLANTED.values()), *ALSO) if says not in dirty.stdout]
    wrong = [f"it does not see a planted mistake: {one.replace(WORD, '***')}" for one in missed]
    if dirty.returncode != 1:
        wrong.append(f"it ended with {dirty.returncode} over planted mistakes, not with 1")
    if clean.returncode != 0:
        wrong.append(f"it ended with {clean.returncode} over a range without any")
    if shut.returncode != 2 or "   shut.7z: " not in shut.stdout:
        wrong.append(f"it ended with {shut.returncode} over a file of the local secret values it cannot read, not with 2 and its name")
    for one in wrong:
        print(f"   {one}")
    for out in {(dirty.stderr if missed or dirty.returncode != 1 else "").strip()[-600:], (clean.stderr if clean.returncode else "").strip()[-600:]} - {""}:
        print(f"   it said: {out}")
    print(f"the scan tested itself first: {len(PLANTED) + len(ALSO) - len(missed)} of {len(PLANTED) + len(ALSO)} planted mistakes found, a clean range is {'clean' if clean.returncode == 0 else 'NOT clean'}")
    return 1 if wrong else 0


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    sys.exit(main(sys.argv[1]))
