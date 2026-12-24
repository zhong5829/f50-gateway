# f50-gateway deploy script (PowerShell 5.1 compatible).
# Uploads the CI-built .apk to the device over SSH (paramiko, stdin pipe -
# dropbear has no SFTP), installs it with apk and checks the service status.
#
# Usage:
#   powershell -File deploy.ps1 -ApkPath .\f50-gateway-0.1.0-r1.apk -DeviceHost 192.168.77.1 -Password <pwd>
#   powershell -File deploy.ps1 -ApkPath .\f50-gateway-0.1.0-r1.apk -DeviceHost 192.168.77.1 -Uninstall
#
# Password source (in order): -Password parameter, $env:F50_SSH_PASSWORD, interactive prompt.
# The password is NEVER hardcoded anywhere.

param(
    [Parameter(Mandatory = $true)][string]$ApkPath,
    [Parameter(Mandatory = $true)][string]$DeviceHost,
    [int]$DevicePort = 22,
    [string]$User = "root",
    [string]$Password = "",
    [switch]$Uninstall,
    [string]$Python = "python"
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path -LiteralPath $ApkPath)) {
    Write-Error "APK file not found: $ApkPath"
    exit 1
}

if ($Password -eq "") {
    if ($env:F50_SSH_PASSWORD -and $env:F50_SSH_PASSWORD -ne "") {
        $Password = $env:F50_SSH_PASSWORD
    } else {
        $Password = Read-Host "SSH password for $User@$DeviceHost"
    }
}
if ($Password -eq "") {
    Write-Error "No password provided (-Password or F50_SSH_PASSWORD)."
    exit 1
}

# Locate a python interpreter (paramiko is a python module).
$pythonExe = $null
foreach ($candidate in @($Python, "python", "py")) {
    $cmd = Get-Command $candidate -ErrorAction SilentlyContinue
    if ($cmd) {
        $pythonExe = $candidate
        break
    }
}
if (-not $pythonExe) {
    Write-Error "python interpreter not found. Install python 3 with 'pip install paramiko'."
    exit 1
}

$pyCode = @'
import argparse
import sys
import time

try:
    import paramiko
except ImportError:
    print("ERROR: paramiko not installed. Run: pip install paramiko", file=sys.stderr)
    sys.exit(2)

PKG = "f50-gateway"
REMOTE_APK = "/tmp/f50-gateway.apk"
INIT = "/etc/init.d/f50-gateway"

p = argparse.ArgumentParser()
p.add_argument("--apk", required=True)
p.add_argument("--host", required=True)
p.add_argument("--port", type=int, default=22)
p.add_argument("--user", default="root")
p.add_argument("--password", required=True)
p.add_argument("--uninstall", action="store_true")
args = p.parse_args()

with open(args.apk, "rb") as f:
    apk_bytes = f.read()
print("APK: %s (%d bytes)" % (args.apk, len(apk_bytes)))

client = paramiko.SSHClient()
client.set_missing_host_key_policy(paramiko.AutoAddPolicy())
print("Connecting %s:%d as %s ..." % (args.host, args.port, args.user))
client.connect(args.host, port=args.port, username=args.user,
               password=args.password, timeout=20,
               look_for_keys=False, allow_agent=False)


def run(cmd, timeout=180):
    stdin, stdout, stderr = client.exec_command(cmd, timeout=timeout)
    out = stdout.read().decode("utf-8", "replace")
    err = stderr.read().decode("utf-8", "replace")
    rc = stdout.channel.recv_exit_status()
    if out.strip():
        print(out.rstrip())
    if err.strip():
        print("[stderr] " + err.rstrip(), file=sys.stderr)
    return rc


def upload_stdin(remote, data):
    chan = client.get_transport().open_session()
    chan.exec_command("cat > '%s'" % remote)
    chan.sendall(data)
    chan.shutdown_write()
    rc = chan.recv_exit_status()
    if rc != 0:
        raise RuntimeError("upload failed, remote rc=%d" % rc)


if args.uninstall:
    rc = run("apk del %s" % PKG)
    if rc == 0:
        run("rm -f %s" % REMOTE_APK)
        print("uninstalled %s (data dir /opt/f50-gateway/data preserved)" % PKG)
    else:
        print("apk del failed rc=%d" % rc, file=sys.stderr)
    sys.exit(rc)

print("Uploading %s -> %s (exec stdin pipe) ..." % (args.apk, REMOTE_APK))
t0 = time.time()
upload_stdin(REMOTE_APK, apk_bytes)
print("Upload done in %.1fs" % (time.time() - t0))

stdin, stdout, stderr = client.exec_command("wc -c < %s" % REMOTE_APK, timeout=30)
device_size = stdout.read().decode("utf-8", "replace").strip()
stdout.channel.recv_exit_status()
try:
    device_size = int(device_size)
except ValueError:
    device_size = -1
if device_size != len(apk_bytes):
    print("ERROR: size mismatch: local=%d device=%s" % (len(apk_bytes), device_size),
          file=sys.stderr)
    sys.exit(3)
print("Size verified: %d bytes" % device_size)

print("Installing: apk add --allow-untrusted --no-network %s" % REMOTE_APK)
rc = run("apk add --allow-untrusted --no-network %s" % REMOTE_APK)
if rc != 0:
    print("apk add failed rc=%d" % rc, file=sys.stderr)
    sys.exit(rc)

print("Service status:")
run("%s status" % INIT)
run("test -f /etc/f50-gateway/token && echo 'token file present' || echo 'token file missing'")

print("Done. Token is at /etc/f50-gateway/token on the device.")
sys.exit(0)
'@

$tmpPy = Join-Path $env:TEMP ("f50-deploy-" + [guid]::NewGuid().ToString("N") + ".py")
[System.IO.File]::WriteAllText($tmpPy, $pyCode)

$pyArgs = @("--apk", $ApkPath, "--host", $DeviceHost, "--port", $DevicePort,
            "--user", $User, "--password", $Password)
if ($Uninstall) {
    $pyArgs += "--uninstall"
}

try {
    if ($pythonExe -eq "py") {
        & py -3 $tmpPy @pyArgs
    } else {
        & $pythonExe $tmpPy @pyArgs
    }
    $exitCode = $LASTEXITCODE
} finally {
    Remove-Item -LiteralPath $tmpPy -Force -ErrorAction SilentlyContinue
}

exit $exitCode
