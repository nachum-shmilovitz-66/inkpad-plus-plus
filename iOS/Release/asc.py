# -*- coding: utf-8 -*-
"""App Store Connect for the iOS release (MAC-106): scripts/release-ios.sh calls it.

    python3 iOS/Release/asc.py check         the app record, bundle id and App Store profile
    python3 iOS/Release/asc.py setup         register the bundle id and make the App Store
                                             profile (the app record itself is made by hand
                                             in App Store Connect: the API cannot create apps)
    python3 iOS/Release/asc.py next-build    the next free build number
    python3 iOS/Release/asc.py wait <build>  wait until Apple has processed the build

The private key is never in this repository: ~/.appstoreconnect/private_keys/AuthKey_<KEY_ID>.p8,
KEY_ID being $ASC_KEY_ID (default PY49685HK7). Python built as a framework does not trust the
system roots: export SSL_CERT_FILE=$(python3 -c "import certifi;print(certifi.where())") first.
"""
import base64, json, os, sys, time, urllib.error, urllib.request

KEY_ID = os.environ.get("ASC_KEY_ID") or "PY49685HK7"
ISSUER = "fd8eb9b6-258a-4fd7-9586-c43b37aa1e7c"
KEY_PATH = os.path.expanduser("~/.appstoreconnect/private_keys/AuthKey_%s.p8" % KEY_ID)
BUNDLE_ID = "app.inkpad.Inkpad"
PROFILE_NAME = "Inkpad++ App Store"


def _b64(raw):
    return base64.urlsafe_b64encode(raw).rstrip(b"=")


def token():
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec, utils as asym_utils
    with open(KEY_PATH, "rb") as fh:
        key = serialization.load_pem_private_key(fh.read(), password=None)
    now = int(time.time())
    header = {"alg": "ES256", "kid": KEY_ID, "typ": "JWT"}
    claims = {"iss": ISSUER, "iat": now, "exp": now + 1200, "aud": "appstoreconnect-v1"}
    signing_input = (_b64(json.dumps(header, separators=(",", ":")).encode()) + b"." +
                     _b64(json.dumps(claims, separators=(",", ":")).encode()))
    r, s = asym_utils.decode_dss_signature(key.sign(signing_input, ec.ECDSA(hashes.SHA256())))
    return (signing_input + b"." + _b64(r.to_bytes(32, "big") + s.to_bytes(32, "big"))).decode()


def call(method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request("https://api.appstoreconnect.apple.com" + path, data=data, method=method)
    req.add_header("Authorization", "Bearer " + token())
    if data:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req) as resp:
            return resp.status, json.loads(resp.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode() or "{}")


def get(path):
    status, out = call("GET", path)
    if status != 200:
        sys.exit("App Store Connect said HTTP %s: %s" % (status, out))
    return out["data"]


def app_id():
    apps = get("/v1/apps?filter[bundleId]=%s&fields[apps]=bundleId" % BUNDLE_ID)
    return apps[0]["id"] if apps else None


def bundle_id():
    found = [b for b in get("/v1/bundleIds?filter[identifier]=%s&fields[bundleIds]=identifier" % BUNDLE_ID)
             if b["attributes"]["identifier"] == BUNDLE_ID]
    return found[0]["id"] if found else None


def profile():
    found = get("/v1/profiles?filter[name]=%s&filter[profileState]=ACTIVE&fields[profiles]=name,profileContent"
                % urllib.request.quote(PROFILE_NAME))
    return found[0] if found else None


def check():
    missing = []
    if not bundle_id():
        missing.append("bundle id %s (python3 iOS/Release/asc.py setup)" % BUNDLE_ID)
    if not profile():
        missing.append("profile '%s' (python3 iOS/Release/asc.py setup)" % PROFILE_NAME)
    if not app_id():
        missing.append("the app record: App Store Connect > Apps > + > New App, iOS, name Inkpad++, "
                       "bundle id %s, SKU inkpad-plus-plus" % BUNDLE_ID)
    if missing:
        sys.exit("missing in App Store Connect:\n  " + "\n  ".join(missing))
    print("App Store Connect is ready: app %s" % app_id())


def setup():
    bid = bundle_id()
    if not bid:
        status, out = call("POST", "/v1/bundleIds", {"data": {"type": "bundleIds", "attributes": {
            "identifier": BUNDLE_ID, "name": "Inkpad++", "platform": "IOS"}}})
        if status != 201:
            sys.exit("could not register %s: HTTP %s %s" % (BUNDLE_ID, status, out))
        bid = out["data"]["id"]
        print("registered bundle id %s" % BUNDLE_ID)
    found = profile()
    if not found:
        certs = [c for c in get("/v1/certificates?filter[certificateType]=DISTRIBUTION&fields[certificates]=name,expirationDate")]
        if not certs:
            sys.exit("no Apple Distribution certificate in the team")
        status, out = call("POST", "/v1/profiles", {"data": {"type": "profiles",
            "attributes": {"name": PROFILE_NAME, "profileType": "IOS_APP_STORE"},
            "relationships": {"bundleId": {"data": {"type": "bundleIds", "id": bid}},
                              "certificates": {"data": [{"type": "certificates", "id": c["id"]} for c in certs]}}}})
        if status != 201:
            sys.exit("could not make the profile: HTTP %s %s" % (status, out))
        found = out["data"]
        print("made profile '%s'" % PROFILE_NAME)
    install(found)


def install(found):
    """Puts the profile where Xcode looks for it, named by its UUID as Xcode does."""
    import plistlib, re
    raw = base64.b64decode(found["attributes"]["profileContent"])
    uuid = plistlib.loads(re.search(rb"<\?xml.*</plist>", raw, re.S).group(0))["UUID"]
    for folder in ("~/Library/Developer/Xcode/UserData/Provisioning Profiles", "~/Library/MobileDevice/Provisioning Profiles"):
        path = os.path.expanduser(folder)
        os.makedirs(path, exist_ok=True)
        with open(os.path.join(path, uuid + ".mobileprovision"), "wb") as fh:
            fh.write(raw)
    print("installed profile %s" % uuid)


def builds(extra=""):
    return get("/v1/builds?filter[app]=%s&limit=200&fields[builds]=version,processingState%s" % (app_id(), extra))


def next_build():
    numbers = [int(b["attributes"]["version"]) for b in builds() if b["attributes"]["version"].isdigit()]
    print(max(numbers, default=0) + 1)


def wait(build, minutes=40):
    deadline = time.time() + minutes * 60
    while time.time() < deadline:
        found = builds("&filter[version]=%s" % build)
        state = found[0]["attributes"]["processingState"] if found else "NOT YET LISTED"
        print("build %s: %s" % (build, state), flush=True)
        if state == "VALID":
            return
        if state in ("FAILED", "INVALID"):
            sys.exit("Apple rejected build %s: %s" % (build, state))
        time.sleep(30)
    sys.exit("build %s was not processed within %d minutes" % (build, minutes))


if __name__ == "__main__":
    command = sys.argv[1] if len(sys.argv) > 1 else ""
    if command == "check":
        check()
    elif command == "setup":
        setup()
    elif command == "install-profile":
        install(profile() or sys.exit("no profile '%s'" % PROFILE_NAME))
    elif command == "next-build":
        next_build()
    elif command == "wait":
        wait(sys.argv[2])
    else:
        sys.exit(__doc__)
