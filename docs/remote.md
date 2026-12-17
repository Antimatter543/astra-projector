# Astra Remote

![Astra Remote connected to the projector](images/remote.png)

Search for **Astra Remote** in the laptop application menu. To recreate the shortcut after moving the repository, run `./tools/install-remote.sh`. Its only desktop change is the per-user file `local.astra.remote.desktop` in the XDG applications directory. Remove that one entry to undo registration. Nothing starts automatically.

Run `./tools/remote.py` from the lab directory on the laptop. The desktop window uses the system Python 3 and PyQt5. It needs ProjectorLab and a previously paired projector with debugging active. The laptop can stay online. The projector should remain isolated.

Choose **Astra Home** for the new app or **Home** for the stock launcher. HDMI opens the projector's input selector. Playback commands go to Android on the projector. They do not control a video playing on the laptop over HDMI.

| Keyboard | Action |
|---|---|
| Arrows, Enter, Esc | Navigate, select, go back |
| A, W, Home | Astra Home, Astra Media, stock Home |
| Space | Play or pause |
| +, −, M | Volume up, down, mute |

**Reconnect** runs the same build and route checks as `tools/connect.sh`. If Android shows a different connection port, use `./tools/remote.py --port 12345` with that number. Connection status reflects the last command. Closing the panel does not disable debugging or end the hotspot.

This is a laptop-only app. It accepts a fixed list of commands, opens no network listener, and stores no login credentials. It does not start at boot.

Run `./tools/remote.py --preview` to try the controls without contacting the projector. Run `/usr/bin/python3 -B tools/test_remote.py` for offscreen tests using simulated connections.
