#!/usr/bin/env python3
"""
Companion LAN server & Basic-mode patrol orchestrator for Temi Inspector.

Implements Section 4.3 of the thesis:
  1. Server mode (`--mode server`):
     - GET  /time        -> returns {"server_time_ms": ...} for 50-sample RTT clock sync.
     - WS   /ws/frames   -> receives JPEG + synchronized pose packets from Temi, verifies SHA-256
                            integrity, computes L_red and L_total = t_map - t_cap_synced, and
                            writes frames + server_log.csv.
  2. Orchestrator mode (`--mode patrol`):
     - Polls Temi's on-device HTTP control API (http://<temi-ip>:8088/status), waits for
       motion -> 2.0 s IMU stabilization at each waypoint Wp1..Wp6 (or triggers captures on
       demand) while you dispatch Temi natively via the Temi Mobile App or screen.

Dependencies for `--mode server`:
  pip install fastapi uvicorn websockets
(`--mode patrol` uses Python standard library only.)
"""

import argparse
import base64
import csv
import hashlib
import json
import os
import time
import urllib.parse
import urllib.request
from pathlib import Path


def http_json(base_url: str, path: str) -> dict:
    url = f"{base_url.rstrip('/')}{path}"
    with urllib.request.urlopen(url, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


def run_server(host: str, port: int, out_dir: str) -> None:
    try:
        from fastapi import FastAPI, WebSocket, WebSocketDisconnect
        import uvicorn
    except ImportError as exc:
        raise SystemExit(
            "Install server dependencies first: pip install fastapi uvicorn websockets"
        ) from exc

    base_path = Path(out_dir)
    base_path.mkdir(parents=True, exist_ok=True)
    app = FastAPI(title="Temi Inspector LAN Server")

    @app.get("/time")
    async def get_time():
        return {"server_time_ms": time.time() * 1000.0}

    @app.websocket("/ws/frames")
    async def ws_frames(ws: WebSocket):
        await ws.accept()
        print("[WS] Temi client connected")
        try:
            while True:
                raw = await ws.receive_text()
                t_recv_ms = time.time() * 1000.0
                pkt = json.loads(raw)

                jpeg_bytes = base64.b64decode(pkt["image_jpeg_b64"])
                actual_sha = hashlib.sha256(jpeg_bytes).hexdigest()
                expected_sha = pkt.get("sha256", "")
                if expected_sha and actual_sha != expected_sha:
                    print(f"[WARN] Corrupt packet frame_id={pkt.get('frame_id')} (SHA-256 mismatch); discarded")
                    continue

                session = pkt.get("session", "default_session")
                sess_dir = base_path / session
                sess_dir.mkdir(parents=True, exist_ok=True)

                filename = pkt.get("filename", f"frame_{pkt.get('frame_id', 0):04d}.jpg")
                (sess_dir / filename).write_bytes(jpeg_bytes)

                # Placeholder for PyTorch Conv-AE / f-AnoGAN inference + homography hook:
                t_map_ms = time.time() * 1000.0
                t_cap_synced_ms = float(pkt.get("t_cap_synced_ms", pkt.get("t_cap_ms", t_recv_ms)))
                l_red_ms = t_recv_ms - t_cap_synced_ms
                l_total_ms = t_map_ms - t_cap_synced_ms

                log_path = sess_dir / "server_log.csv"
                write_header = not log_path.exists()
                with log_path.open("a", newline="", encoding="utf-8") as f:
                    writer = csv.writer(f)
                    if write_header:
                        writer.writerow([
                            "frame_id", "filename", "t_cap_ms", "t_cap_synced_ms",
                            "t_recv_ms", "t_map_ms", "l_red_ms", "l_total_ms",
                            "mode", "waypoint", "x_r", "y_r", "theta_r",
                            "imu_yaw_rad", "pose_source", "nav_status", "lux", "sha256"
                        ])
                    writer.writerow([
                        pkt.get("frame_id"), filename, pkt.get("t_cap_ms"),
                        f"{t_cap_synced_ms:.2f}", f"{t_recv_ms:.2f}", f"{t_map_ms:.2f}",
                        f"{l_red_ms:.2f}", f"{l_total_ms:.2f}",
                        pkt.get("mode"), pkt.get("waypoint"),
                        pkt.get("x_r"), pkt.get("y_r"), pkt.get("theta_r"),
                        pkt.get("imu_yaw_rad"), pkt.get("pose_source"),
                        pkt.get("nav_status"), pkt.get("lux"), actual_sha
                    ])

                print(
                    f"[FRAME] {session}/{filename} | wp={pkt.get('waypoint')} "
                    f"| pose=({pkt.get('x_r'):.2f}, {pkt.get('y_r'):.2f}, {pkt.get('theta_r'):.2f}) "
                    f"| nav={pkt.get('nav_status')} | L_red={l_red_ms:.1f}ms L_total={l_total_ms:.1f}ms"
                )
        except WebSocketDisconnect:
            print("[WS] Temi client disconnected")

    print(f"[SERVER] Listening on http://{host}:{port} (WS: ws://<YOUR_IP>:{port}/ws/frames)")
    uvicorn.run(app, host=host, port=port)


def run_patrol(temi_ip: str, temi_port: int, session: str, waypoints: list[str], count: int) -> None:
    base = f"http://{temi_ip}:{temi_port}"
    print(f"[PATROL] Connecting to Temi control API at {base} ...")
    st = http_json(base, "/status")
    print(f"[PATROL] Connected: camera_open={st['camera_open']} ws_connected={st['ws_connected']} lux={st['lux_sensor']}")

    http_json(base, f"/session?name={urllib.parse.quote(session)}")
    http_json(base, "/sync_clock")
    time.sleep(1.5)

    for wp in waypoints:
        http_json(base, f"/waypoint?name={urllib.parse.quote(wp)}")
        input(f"\n>>> Envía a Temi nativamente hacia '{wp}' (app móvil o pantalla) y presiona ENTER cuando llegue...")

        # Wait until IMU confirms >= 2.0 s stabilization
        print(f"[PATROL] Verificando estabilización IMU >= 2.0 s en {wp}...")
        while True:
            st = http_json(base, "/status")
            still_ms = st.get("imu_still_ms", 0)
            moving = st.get("imu_moving", True)
            if not moving and still_ms >= 2000:
                break
            time.sleep(0.25)

        res = http_json(base, f"/capture?waypoint={urllib.parse.quote(wp)}&count={count}&spacing_ms=400&mode=STATIC_000")
        print(f"[PATROL] Captura disparada en {wp}: {res}")
        time.sleep(count * 0.45 + 0.5)

    print("\n[PATROL] Recorrido completado.")


def main() -> None:
    parser = argparse.ArgumentParser(description="Temi Inspector LAN Server & Basic Patrol Orchestrator")
    parser.add_argument("--mode", choices=["server", "patrol"], default="server")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8000)
    parser.add_argument("--out-dir", default="received_datasets")
    parser.add_argument("--temi-ip", default="192.168.0.116")
    parser.add_argument("--temi-port", type=int, default=8088)
    parser.add_argument("--session", default=f"patrol_{int(time.time())}")
    parser.add_argument("--waypoints", nargs="+", default=["Wp1", "Wp2", "Wp3", "Wp4", "Wp5", "Wp6"])
    parser.add_argument("--count", type=int, default=3)
    args = parser.parse_args()

    if args.mode == "server":
        run_server(args.host, args.port, args.out_dir)
    else:
        run_patrol(args.temi_ip, args.temi_port, args.session, args.waypoints, args.count)


if __name__ == "__main__":
    main()
