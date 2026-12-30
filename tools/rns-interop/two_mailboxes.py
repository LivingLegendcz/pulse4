#!/usr/bin/env python3
"""
One reference RNS 1.6.2 transport node with an LXMF 1.3.2 propagation node, for TwoMailboxesReferenceTest.
Three of these run side by side (two linked, one apart); automatic peering is off, so neither hands its messages over to the other.

Usage: two_mailboxes.py <workdir> <tcp port> [port of the other node to connect to]
"""
import json
import os
import sys
import time

work, port = sys.argv[1], int(sys.argv[2])
uplink = int(sys.argv[3]) if len(sys.argv) > 3 else None
cfg = os.path.join(work, "rnscfg")
os.makedirs(cfg, exist_ok=True)
with open(os.path.join(cfg, "config"), "w") as f:
    f.write(f"""
[reticulum]
  enable_transport = Yes
  share_instance = No
  panic_on_interface_error = No
[logging]
  loglevel = 5
[interfaces]
  [[TCP Server]]
    type = TCPServerInterface
    enabled = yes
    listen_ip = 127.0.0.1
    listen_port = {port}
""")
    if uplink:
        f.write(f"""
  [[Uplink]]
    type = TCPClientInterface
    enabled = yes
    target_host = 127.0.0.1
    target_port = {uplink}
""")

import RNS
import LXMF

RNS.logfile = os.path.join(work, "rns.log")
RNS.Reticulum(configdir=cfg, loglevel=5, logdest=RNS.LOG_FILE)
router = LXMF.LXMRouter(identity=RNS.Identity(), storagepath=os.path.join(work, "lxmf"), autopeer=False)
router.enable_propagation()


def write(name, text):
    path = os.path.join(work, name)
    with open(path + ".tmp", "w") as out:
        out.write(text)
    os.replace(path + ".tmp", path)


write("info.json", json.dumps({
    "rns": RNS.__version__, "lxmf": LXMF.__version__, "mailbox": router.propagation_destination.hash.hex(),
    "stamps_enforced": bool(RNS.Transport.STAMPS_ENFORCED and RNS.Transport.LR_STAMPS_ENFORCED),
}))
last_announce = 0.0
while True:
    if time.time() - last_announce > 10:
        router.announce_propagation_node()
        last_announce = time.time()
    write("entries", str(len(router.propagation_entries)))
    time.sleep(0.25)
