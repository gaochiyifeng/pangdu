"""Interactive release transport. Credentials are prompted, never saved or printed."""
import getpass
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).parent / "publish-runtime"))
import paramiko

client = paramiko.SSHClient()
client.load_host_keys(str(Path.home() / ".ssh" / "known_hosts"))
password = getpass.getpass("Server password: ")
try:
    client.connect("relay-2.example.com", port=22, username="root", password=password,
                   look_for_keys=False, allow_agent=False, timeout=20,
                   auth_timeout=20, banner_timeout=20)
    client.get_transport().set_keepalive(20)
finally:
    password = None
print("CONNECTED", flush=True)
try:
    for line in sys.stdin:
        try:
            request = json.loads(line)
            if request["action"] == "close":
                break
            if request["action"] == "run":
                stdin, stdout, stderr = client.exec_command(request["command"], timeout=120)
                stdin.close()
                output, error = stdout.read().decode(), stderr.read().decode()
                print(json.dumps({"exit": stdout.channel.recv_exit_status(), "output": output,
                                  "error": error}, ensure_ascii=False), flush=True)
            elif request["action"] == "upload":
                with client.open_sftp() as sftp:
                    sftp.get_channel().settimeout(60)
                    sftp.put(request["local"], request["remote"])
                print(json.dumps({"uploaded": request["remote"]}), flush=True)
            else:
                raise ValueError("Unsupported action")
        except Exception as exc:
            print(json.dumps({"error": str(exc)}), flush=True)
finally:
    client.close()
