# seamless - High-performance cross-platform file transfer utility.
# Copyright (C) 2025 Iman Zamani
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with this program. If not, see <https://www.gnu.org/licenses/>.

import customtkinter as ctk
import socket
import threading
import os
from tkinter import filedialog, messagebox
import time
import json
import queue
import uuid
from pathlib import Path

UDP_PORT = 5000
TCP_PORT = 5001
BUFFER_SIZE = 1024 * 1024      # 1 MB chunks (was 64 KB)
SEPARATOR = "<SEPARATOR>"
UI_UPDATE_INTERVAL = 0.1        # seconds between progress-bar refreshes

# --- Fast (v2) protocol: several persistent connections in parallel ---
# A single TCP connection over Wi-Fi rarely fills the link, and a new connection per
# file is slow for many small files. v2 opens FAST_STREAMS connections that stay open
# and pull jobs from a shared queue; big files are split into FAST_CHUNK ranges that
# the receiver writes at their offset. Each job is: JSON header line + raw bytes, and
# the receiver answers "OK\n" when it is written. Every connection first "joins" its session
# ({"s":..,"c":..,"t":..,"j":1} -> "OK") before taking work, so the receiver always knows how
# many connections belong to a transfer. Old peers (no listener on FAST_PORT) automatically
# get the original one-file-per-connection protocol on TCP_PORT.
FAST_PORT = 5002
FAST_STREAMS = 4
FAST_CHUNK = 16 * 1024 * 1024
FAST_SPLIT_THRESHOLD = 32 * 1024 * 1024
FAST_READ_TIMEOUT = 120     # seconds idle while waiting for the next header / ack
FAST_ABANDON_GRACE = 5      # seconds after a session's last connection closes before discarding

# Updating the Tk widgets for every network chunk flooded the UI thread with
# thousands of callbacks per second and was the main cause of slow transfers.
# Progress is now refreshed at most every UI_UPDATE_INTERVAL seconds.

# --- FUTURISTIC THEME COLORS ---
BG_COLOR = "#050505"
FRAME_COLOR = "#0A0A0A"
PRIMARY_PURPLE = "#7000FF"
HOVER_PURPLE = "#A200FF"
TEXT_COLOR = "#FFFFFF"
MUTED_TEXT = "#888888"

ctk.set_appearance_mode("Dark")

class CircularProgress(ctk.CTkCanvas):
    """Custom circular progress bar for individual file tracking."""
    def __init__(self, parent, size=26, bg_color=FRAME_COLOR, **kwargs):
        super().__init__(parent, width=size, height=size, bg=bg_color, highlightthickness=0, **kwargs)
        self.size = size
        self.set(0)

    def set(self, progress):
        self.delete("all")
        pad = 2
        if progress >= 1.0:
            # Draw a full outer ring
            self.create_oval(pad, pad, self.size-pad, self.size-pad, outline=HOVER_PURPLE, width=3)
            # Draw a checkmark inside
            scale = self.size / 24.0
            self.create_line(6*scale, 12*scale, 10*scale, 16*scale, fill=HOVER_PURPLE, width=3, capstyle="round", joinstyle="round")
            self.create_line(10*scale, 16*scale, 18*scale, 8*scale, fill=HOVER_PURPLE, width=3, capstyle="round", joinstyle="round")
        else:
            # Dark background ring
            self.create_oval(pad, pad, self.size-pad, self.size-pad, outline="#222222", width=3)
            # Bright purple progress ring
            angle = int(360 * progress)
            if angle > 0:
                self.create_arc(pad, pad, self.size-pad, self.size-pad, start=90, extent=-angle,
                                outline=HOVER_PURPLE, width=3, style="arc")



def hard_close(sock):
    """Close a socket AND wake up any thread blocked on it. A plain close() does not
    interrupt a thread blocked in a makefile() reader, so shut the connection down first."""
    try:
        sock.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass
    try:
        sock.close()
    except OSError:
        pass


def format_speed(bytes_count, seconds):
    if seconds <= 0:
        return ""
    return f"{bytes_count / seconds / (1024 * 1024):.1f} MB/s"


def format_size(n):
    for unit in ("B", "KB", "MB", "GB"):
        if n < 1024 or unit == "GB":
            return f"{n:.0f} {unit}" if unit == "B" else f"{n:.2f} {unit}"
        n /= 1024

class SeamlessApp(ctk.CTk):
    def __init__(self):
        super().__init__()
        self.title("Seamless Desktop")
        self.geometry("650x650")
        self.configure(fg_color=BG_COLOR)

        self.username = f"User_{os.getpid()}"
        self.peers = {}
        self.selected_files = []
        self.server_running = False
        self.current_state = "menu" # Tracks where the back button should go
        self.cancel_transfer = False # Flag for mid-transfer cancellation
        self.active_socket = None
        self.active_receive_sockets = []
        self.fast_sessions = {}
        self.fast_failed_ids = set()     # sessions that failed: refuse late chunks for them
        self.fast_completed_ids = set()  # sessions that finished: don't restart them
        self.fast_lock = threading.Lock()
        self.rx_last_ui = 0.0
        # --- HEADER & NAVIGATION ---
        self.header_frame = ctk.CTkFrame(self, fg_color="transparent")
        self.header_frame.pack(fill="x", padx=20, pady=(20, 0))

        self.btn_back = ctk.CTkButton(self.header_frame, text="← Back", width=60,
                                      fg_color="transparent", hover_color="#1A1A1A",
                                      text_color=MUTED_TEXT, font=("Arial", 14, "bold"),
                                      command=self.handle_back_button)
        self.btn_back.pack(side="left")
        self.btn_back.pack_forget()

        self.lbl_title = ctk.CTkLabel(self.header_frame, text="SEAMLESS",
                                      font=("Arial Black", 24), text_color=PRIMARY_PURPLE)
        self.lbl_title.pack(side="left", padx=20)

        self.btn_update_user = ctk.CTkButton(self.header_frame, text="Set", width=40,
                                             fg_color=PRIMARY_PURPLE, hover_color=HOVER_PURPLE,
                                             command=self.update_username)
        self.btn_update_user.pack(side="right")

        self.entry_username = ctk.CTkEntry(self.header_frame, width=130,
                                           fg_color="#111111", border_color=PRIMARY_PURPLE,
                                           placeholder_text="Username")
        self.entry_username.insert(0, self.username)
        self.entry_username.pack(side="right", padx=10)

        # --- MAIN CONTENT AREA ---
        self.main_frame = ctk.CTkFrame(self, fg_color=FRAME_COLOR, corner_radius=15)
        self.main_frame.pack(fill="both", expand=True, padx=20, pady=20)

        # Start background UDP listener for discovery
        threading.Thread(target=self.udp_listener, daemon=True).start()

        self.show_menu()

    # --- NETWORKING HELPERS ---
    def get_local_ip(self):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.connect(("10.255.255.255", 1))
            ip = s.getsockname()[0]
            s.close()
            return ip
        except:
            return "127.0.0.1"

    def get_all_interfaces(self):
        ips = []
        try:
            ips.extend(socket.gethostbyname_ex(socket.gethostname())[2])
        except Exception:
            pass
        # On many Linux machines the hostname only resolves to 127.0.1.1, which left
        # discovery with no interface to broadcast on. Always include the routed IP.
        ips.append(self.get_local_ip())
        seen = []
        for ip in ips:
            if ip not in seen and not ip.startswith("127."):
                seen.append(ip)
        return seen or ["127.0.0.1"]

    def send_broadcast_packet(self, message):
        for ip in self.get_all_interfaces():
            if ip.startswith("127."):
                continue
            # Limited broadcast plus the usual /24 subnet broadcast (some routers and
            # phones only pass one of the two).
            targets = ["255.255.255.255", ip.rsplit(".", 1)[0] + ".255"]
            try:
                with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                    s.bind((ip, 0))
                    for target in targets:
                        try:
                            s.sendto(message, (target, UDP_PORT))
                        except OSError:
                            pass
            except Exception:
                pass

    def update_username(self):
        self.username = self.entry_username.get()
        messagebox.showinfo("Info", f"Username updated to {self.username}")

    # --- UI NAVIGATION & VIEWS ---
    def clear_main_frame(self):
        for widget in self.main_frame.winfo_children():
            widget.destroy()

    def handle_back_button(self):
        if self.current_state == "select_device":
            self.show_select_files_ui()
        elif self.current_state == "sending":
            self.confirm_cancel()
        elif self.current_state == "receive":
            self.cancel_receiving()
        else:
            self.show_menu()

    def cancel_receiving(self):
        # If there are active transfers, ask for confirmation
        if self.active_receive_sockets:
            confirm = messagebox.askyesno("Cancel Receiving",
                                          "Files are currently being received.\nAre you sure you want to cancel?")
            if not confirm:
                return

        # Shut down the server flag
        self.server_running = False

        # Force close all active client sockets to break any blocked recv() calls
        for sock in list(self.active_receive_sockets):
            hard_close(sock)
        self.active_receive_sockets.clear()

        self.show_menu()

    def update_navigation(self, state):
        self.current_state = state
        if state == "menu":
            self.btn_back.pack_forget() # Hide back button on main menu
        else:
            self.btn_back.pack(side="left", before=self.lbl_title) # Show on all other pages

    def show_menu(self):
        self.clear_main_frame()
        self.server_running = False
        self.cancel_transfer = False
        self.update_navigation("menu")

        lbl_welcome = ctk.CTkLabel(self.main_frame, text="What would you like to do?", font=("Arial", 18))
        lbl_welcome.pack(pady=(60, 40))

        btn_send = ctk.CTkButton(self.main_frame, text="SEND FILES", width=250, height=70,
                                 font=("Arial", 16, "bold"), fg_color=PRIMARY_PURPLE,
                                 hover_color=HOVER_PURPLE, command=self.show_select_files_ui)
        btn_send.pack(pady=10)

        btn_receive = ctk.CTkButton(self.main_frame, text="RECEIVE FILES", width=250, height=70,
                                    font=("Arial", 16, "bold"), fg_color="transparent",
                                    border_width=2, border_color=PRIMARY_PURPLE, hover_color="#1A1A1A",
                                    command=self.show_receive_ui)
        btn_receive.pack(pady=20)

    # --- SENDING WORKFLOW ---
    # Page 1: Select Files
    def show_select_files_ui(self):
        self.clear_main_frame()
        self.update_navigation("select_files")

        lbl_title = ctk.CTkLabel(self.main_frame, text="STEP 1: Choose Files", font=("Arial", 20, "bold"))
        lbl_title.pack(pady=(20, 10))

        btn_select = ctk.CTkButton(self.main_frame, text="+ Browse Files",
                                   fg_color="#222222", hover_color="#333333", command=self.select_files)
        btn_select.pack(pady=10)

        self.file_list_scroll = ctk.CTkScrollableFrame(self.main_frame, fg_color="#111111")
        self.file_list_scroll.pack(fill="both", expand=True, padx=30, pady=10)

        self.btn_next = ctk.CTkButton(self.main_frame, text="Next: Select Device →", height=40,
                                      fg_color=PRIMARY_PURPLE, hover_color=HOVER_PURPLE,
                                      state="disabled", command=self.show_select_device_ui)
        self.btn_next.pack(pady=20, padx=30, fill="x")

        self.refresh_file_list_ui()

    def select_files(self):
        files = filedialog.askopenfilenames()
        if files:
            self.selected_files = list(files)
            self.refresh_file_list_ui()

    def refresh_file_list_ui(self):
        for widget in self.file_list_scroll.winfo_children():
            widget.destroy()

        if self.selected_files:
            self.btn_next.configure(state="normal")
            for f in self.selected_files:
                filename = os.path.basename(f)
                filesize = os.path.getsize(f) / (1024 * 1024)
                lbl = ctk.CTkLabel(self.file_list_scroll, text=f"📄 {filename} ({filesize:.2f} MB)", font=("Arial", 14))
                lbl.pack(anchor="w", pady=2)
        else:
            self.btn_next.configure(state="disabled")

    # Page 2: Select Device
    def show_select_device_ui(self):
        self.clear_main_frame()
        self.update_navigation("select_device")

        lbl_title = ctk.CTkLabel(self.main_frame, text="STEP 2: Select Destination", font=("Arial", 20, "bold"))
        lbl_title.pack(pady=(20, 10))

        btn_scan = ctk.CTkButton(self.main_frame, text="↻ Refresh Network Scan",
                                 fg_color="#222222", hover_color="#333333", command=self.scan_network)
        btn_scan.pack(pady=10)

        self.device_list_frame = ctk.CTkScrollableFrame(self.main_frame, fg_color="#111111")
        self.device_list_frame.pack(fill="both", expand=True, padx=30, pady=10)

        self.scan_network()

    # Page 3: Sending Progress
    def show_sending_progress_ui(self, target_ip, target_name):
        self.clear_main_frame()
        self.update_navigation("sending")
        self.cancel_transfer = False # Reset flag when entering page

        lbl_title = ctk.CTkLabel(self.main_frame, text=f"Sending to {target_name}...", font=("Arial", 20, "bold"))
        lbl_title.pack(pady=(20, 10))

        # Overall Progress
        self.lbl_overall = ctk.CTkLabel(self.main_frame, text="Total Progress: 0%", font=("Arial", 14), text_color=MUTED_TEXT)
        self.lbl_overall.pack(pady=(5, 0))

        self.overall_progress_bar = ctk.CTkProgressBar(self.main_frame, width=400, height=10,
                                                       progress_color=PRIMARY_PURPLE, fg_color="#222222")
        self.overall_progress_bar.set(0)
        self.overall_progress_bar.pack(pady=10)

        # Individual Files Frame
        self.progress_scroll = ctk.CTkScrollableFrame(self.main_frame, fg_color="#111111")
        self.progress_scroll.pack(fill="both", expand=True, padx=30, pady=10)

        self.file_progress_widgets = {}

        for f in self.selected_files:
            row_frame = ctk.CTkFrame(self.progress_scroll, fg_color="transparent")
            row_frame.pack(fill="x", pady=5)

            # Use Grid geometry manager to strictly isolate UI elements into uncrossable columns
            row_frame.grid_columnconfigure(0, weight=0, minsize=40) # Locks the circle's cell width
            row_frame.grid_columnconfigure(1, weight=1) # Allows the text to take remaining space

            # Column 0: Circular Progress Bar
            circ_prog = CircularProgress(row_frame, size=26, bg_color="#111111")
            circ_prog.grid(row=0, column=0, padx=(5, 5), sticky="w")
            self.file_progress_widgets[f] = circ_prog

            # Column 1: Filename text
            filename = os.path.basename(f)
            lbl = ctk.CTkLabel(row_frame, text=filename, font=("Arial", 14), anchor="w", justify="left")
            lbl.grid(row=0, column=1, padx=(0, 10), sticky="w")

        # Cancel Button
        self.btn_cancel = ctk.CTkButton(self.main_frame, text="Cancel Transfer", fg_color="#C0392B",
                                        hover_color="#922B21", font=("Arial", 14, "bold"),
                                        command=self.confirm_cancel)
        self.btn_cancel.pack(pady=(10, 20))

        # Start thread
        threading.Thread(target=self.process_send_files, args=(target_ip,), daemon=True).start()

    def confirm_cancel(self):
        confirm = messagebox.askyesno("Cancel Transfer",
                                      "Are you sure you want to abort?\nPartial files may remain on the receiver's device.")
        if confirm:
            self.cancel_transfer = True
            self.btn_cancel.configure(state="disabled", text="Cancelling...")

            # kill the active socket(s) to break any blocked network calls
            if hasattr(self, 'active_socket') and self.active_socket:
                try:
                    self.active_socket.close()
                except Exception:
                    pass
            for sock in list(getattr(self, "fast_send_sockets", [])):
                hard_close(sock)

    # --- SENDING LOGIC (THREADED) ---
    def probe_fast(self, target_ip):
        """True if the receiver speaks the fast v2 protocol."""
        try:
            with socket.create_connection((target_ip, FAST_PORT), timeout=2):
                return True
        except OSError:
            return False

    def process_send_files(self, target_ip):
        if self.probe_fast(target_ip):
            self.process_send_files_fast(target_ip)
        else:
            self.process_send_files_legacy(target_ip)

    def process_send_files_fast(self, target_ip):
        try:
            self._process_send_files_fast(target_ip)
        except Exception as e:  # e.g. a selected file was deleted
            if self.cancel_transfer:
                self.after(0, self.show_cancelled_and_return)
            else:
                self.after(0, lambda err=e: messagebox.showerror("Transfer Error", f"Transfer failed: {err}"))
                self.after(0, self.show_menu)

    def _process_send_files_fast(self, target_ip):
        files = list(self.selected_files)
        sizes = [os.path.getsize(f) for f in files]
        total = sum(sizes)
        session = uuid.uuid4().hex[:16]

        jobs = queue.Queue()
        job_count = 0
        for i, size in enumerate(sizes):
            if size < FAST_SPLIT_THRESHOLD:
                jobs.put((i, 0, size)); job_count += 1
            else:
                for off in range(0, size, FAST_CHUNK):
                    jobs.put((i, off, min(FAST_CHUNK, size - off))); job_count += 1

        sent = [0] * len(files)
        lock = threading.Lock()
        errors = []
        sockets = []
        self.fast_send_sockets = sockets
        state = {"done": False}
        start = time.monotonic()

        def close_all():
            for sock in list(sockets):
                hard_close(sock)

        def worker():
            try:
                sock = socket.create_connection((target_ip, FAST_PORT), timeout=5)
            except Exception as e:
                if not self.cancel_transfer:
                    errors.append(e)
                    close_all()
                return
            sockets.append(sock)
            try:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                sock.settimeout(FAST_READ_TIMEOUT)
                rfile = sock.makefile("rb")

                def await_ok():
                    ack = rfile.readline()
                    if ack.strip() != b"OK":
                        raise ConnectionError(ack.decode("utf-8", "replace").strip() or "receiver closed the connection")

                # join the session before taking any job
                join = json.dumps({"v": 2, "s": session, "c": len(files), "t": total, "j": 1})
                sock.sendall(join.encode("utf-8") + b"\n")
                await_ok()

                while not self.cancel_transfer and not errors:
                    try:
                        i, off, length = jobs.get_nowait()
                    except queue.Empty:
                        break
                    header = json.dumps({"v": 2, "s": session, "i": i, "c": len(files), "t": total,
                                         "n": os.path.basename(files[i]), "z": sizes[i],
                                         "o": off, "l": length})
                    sock.sendall(header.encode("utf-8") + b"\n")
                    if length:
                        with open(files[i], "rb") as f:
                            done = 0
                            while done < length:
                                if self.cancel_transfer:
                                    raise ConnectionAbortedError("cancelled")
                                n = sock.sendfile(f, offset=off + done,
                                                  count=min(4 * 1024 * 1024, length - done))
                                if not n:
                                    raise IOError(f"{os.path.basename(files[i])} is shorter than expected")
                                done += n
                                with lock:
                                    sent[i] += n
                    await_ok()
            except Exception as e:
                if not self.cancel_transfer:
                    errors.append(e)
                    close_all()
            finally:
                try:
                    sock.close()
                except Exception:
                    pass

        def poll_ui():
            try:
                with lock:
                    snapshot = list(sent)
                done_bytes = sum(snapshot)
                overall = done_bytes / total if total else 1.0
                for idx, path in enumerate(files):
                    widget = self.file_progress_widgets.get(path)
                    if widget is not None and widget.winfo_exists():
                        widget.set(snapshot[idx] / sizes[idx] if sizes[idx] else 1.0)
                if self.overall_progress_bar.winfo_exists():
                    self.overall_progress_bar.set(overall)
                    speed = format_speed(done_bytes, time.monotonic() - start)
                    self.lbl_overall.configure(text=f"Total Progress: {int(overall * 100)}%   •   {speed}")
            except Exception:
                return  # screen was closed
            if not state["done"]:
                self.after(int(UI_UPDATE_INTERVAL * 1000), poll_ui)

        self.after(0, poll_ui)
        threads = [threading.Thread(target=worker, daemon=True) for _ in range(max(1, min(FAST_STREAMS, job_count)))]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        state["done"] = True

        if self.cancel_transfer:
            self.after(0, self.show_cancelled_and_return)
        elif errors:
            err = errors[0]
            self.after(0, lambda: messagebox.showerror("Transfer Error", f"Transfer failed: {err}"))
            self.after(0, self.show_menu)
        else:
            elapsed = time.monotonic() - start
            self.last_send_summary = f"{format_size(total)} in {elapsed:.1f} s ({format_speed(total, elapsed)})"
            self.after(0, self.show_success_and_return)

    def process_send_files_legacy(self, target_ip):
        try:
            total_bytes_to_send = sum(os.path.getsize(f) for f in self.selected_files) or 1
            total_bytes_sent = 0
            last_ui = 0.0

            def push_progress(widget, file_prog, overall_prog):
                widget.set(file_prog)
                self.overall_progress_bar.set(overall_prog)
                self.lbl_overall.configure(text=f"Total Progress: {int(overall_prog * 100)}%")

            for filepath in self.selected_files:
                if self.cancel_transfer:
                    break

                filesize = os.path.getsize(filepath)
                filename = os.path.basename(filepath)

                s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                self.active_socket = s    # Store reference for the cancel button
                s.settimeout(10.0)        # Timeout if receiver stops responding for 10s
                try:
                    s.connect((target_ip, TCP_PORT))
                    s.sendall(f"{filename}{SEPARATOR}{filesize}\n".encode())

                    file_bytes_sent = 0
                    circ_widget = self.file_progress_widgets[filepath]

                    with open(filepath, "rb") as f:
                        while file_bytes_sent < filesize:
                            if self.cancel_transfer:
                                break
                            # socket.sendfile() uses the OS zero-copy path where available
                            # (Linux/macOS) and falls back to send() elsewhere.
                            sent = s.sendfile(f, offset=file_bytes_sent,
                                              count=min(BUFFER_SIZE * 4, filesize - file_bytes_sent))
                            if not sent:
                                break
                            file_bytes_sent += sent
                            total_bytes_sent += sent

                            now = time.monotonic()
                            if now - last_ui >= UI_UPDATE_INTERVAL:
                                last_ui = now
                                self.after(0, push_progress, circ_widget,
                                           file_bytes_sent / filesize,
                                           total_bytes_sent / total_bytes_to_send)
                finally:
                    s.close()

                if not self.cancel_transfer:
                    self.after(0, push_progress, circ_widget, 1.0, total_bytes_sent / total_bytes_to_send)

            if self.cancel_transfer:
                self.after(0, self.show_cancelled_and_return)
            else:
                self.after(0, self.show_success_and_return)

        except Exception as e:
            # If the user clicked cancel, closing the socket caused this exception. Let it end gracefully.
            if self.cancel_transfer:
                self.after(0, self.show_cancelled_and_return)
            else:
                # If it was a genuine network drop/timeout, show the error
                self.after(0, lambda err=e: messagebox.showerror("Transfer Error", f"Connection lost: {err}"))
                self.after(0, self.show_menu)

    def show_success_and_return(self):
        summary = getattr(self, "last_send_summary", "")
        self.last_send_summary = ""
        messagebox.showinfo("Success", "All files sent successfully!" + (f"\n\n{summary}" if summary else ""))
        self.selected_files = [] # Clear queue
        self.show_menu()

    def show_cancelled_and_return(self):
        messagebox.showinfo("Cancelled", "File transfer was aborted.")
        self.selected_files = []
        self.show_menu()

    # --- RECEIVING WORKFLOW ---
    def show_receive_ui(self):
        self.clear_main_frame()
        self.update_navigation("receive")
        self.server_running = True

        lbl_anim = ctk.CTkLabel(self.main_frame, text="📡", font=("Arial", 40))
        lbl_anim.pack(pady=(20, 0))

        lbl = ctk.CTkLabel(self.main_frame, text="Awaiting Transmissions...", font=("Arial", 20, "bold"), text_color=PRIMARY_PURPLE)
        lbl.pack(pady=(5, 10))

        # Display all local IPs nicely
        ips = [ip for ip in self.get_all_interfaces() if not ip.startswith("127.")]
        if not ips: ips = ["127.0.0.1 (Local Only)"]
        ip_display = "\n".join([f"• {ip}" for ip in ips])

        lbl_sub = ctk.CTkLabel(self.main_frame, text=f"Visible as: {self.username}\n\nYour IP Addresses:\n{ip_display}",
                               text_color=MUTED_TEXT, justify="center")
        lbl_sub.pack(pady=10)

        self.receive_progress = ctk.CTkProgressBar(self.main_frame, width=400, height=10,
                                                   progress_color=PRIMARY_PURPLE, fg_color="#222222")
        self.receive_progress.set(0)
        self.receive_progress.pack(pady=20)

        self.lbl_status = ctk.CTkLabel(self.main_frame, text="Standing by...", font=("Arial", 14))
        self.lbl_status.pack()

        self.log_box = ctk.CTkTextbox(self.main_frame, height=150, fg_color="#111111", text_color=MUTED_TEXT)
        self.log_box.pack(fill="both", expand=True, padx=30, pady=20)

        threading.Thread(target=self.udp_broadcaster, daemon=True).start()
        threading.Thread(target=self.tcp_server, daemon=True).start()
        threading.Thread(target=self.fast_tcp_server, daemon=True).start()

    # --- NETWORK DISCOVERY METHODS ---
    def scan_network(self):
        self.peers = {}
        for w in self.device_list_frame.winfo_children(): w.destroy()
        lbl_scanning = ctk.CTkLabel(self.device_list_frame, text="Scanning local network...", text_color=MUTED_TEXT)
        lbl_scanning.pack(pady=10)
        try:
            msg = f"DISCOVER:{self.username}".encode()
            threading.Thread(target=self.send_broadcast_packet, args=(msg,), daemon=True).start()
        except Exception as e:
            messagebox.showerror("Network Error", str(e))

    def udp_listener(self):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(('0.0.0.0', UDP_PORT))
        except Exception as e:
            print(f"Failed to bind UDP: {e}")
            return

        while True:
            try:
                data, addr = sock.recvfrom(1024)
                msg = data.decode()

                if msg.startswith("HERE:"):
                    name = msg.split(":")[1]
                    self.peers[addr[0]] = name
                    self.after(0, self.update_peer_list)

                elif msg.startswith("DISCOVER"):
                    if self.server_running:
                        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as rs:
                            rs.sendto(f"HERE:{self.username}".encode(), (addr[0], UDP_PORT))
            except:
                pass

    def udp_broadcaster(self):
        while self.server_running:
            try:
                msg = f"HERE:{self.username}".encode()
                self.send_broadcast_packet(msg)
                time.sleep(2)
            except: break

    def update_peer_list(self):
        if hasattr(self, 'device_list_frame') and self.device_list_frame.winfo_exists():
            for w in self.device_list_frame.winfo_children(): w.destroy()
            if not self.peers:
                ctk.CTkLabel(self.device_list_frame, text="No devices found yet.", text_color=MUTED_TEXT).pack(pady=10)
            for ip, name in self.peers.items():
                btn = ctk.CTkButton(self.device_list_frame, text=f"💻 {name}\n{ip}", height=60,
                                    fg_color="#1A1A1A", hover_color="#2A2A2A", border_width=1, border_color="#333",
                                    command=lambda i=ip, n=name: self.show_sending_progress_ui(i, n))
                btn.pack(pady=5, fill="x", padx=10)

    # --- RECEIVING LOGIC ---
    def fast_tcp_server(self):
        server_socket = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server_socket.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            server_socket.bind(("0.0.0.0", FAST_PORT))
            server_socket.listen(16)
            server_socket.settimeout(1.0)
        except Exception as e:
            print(f"Fast TCP Bind Error: {e}")
            return
        while self.server_running:
            try:
                client, _ = server_socket.accept()
                threading.Thread(target=self.handle_fast_connection, args=(client,), daemon=True).start()
            except socket.timeout:
                continue
            except Exception:
                break
        server_socket.close()
        # receive mode ended: discard anything half-received
        with self.fast_lock:
            sessions = list(self.fast_sessions.values())
        for sess in sessions:
            self._fast_fail(sess)

    def _fast_fail(self, sess):
        with sess["lock"]:
            if sess["failed"]:
                return
            sess["failed"] = True
            # Files another thread still has open are deleted by that thread when it closes
            # them (Windows can't delete a file that is open).
            closed_partials = [f for f in sess["files"].values() if not f["done"] and f["writers"] == 0]
        for f in closed_partials:
            self._delete_partial(f)
        with self.fast_lock:
            self.fast_sessions.pop(sess["id"], None)
            self.fast_failed_ids.add(sess["id"])

    @staticmethod
    def _delete_partial(fs):
        try:
            fs["path"].unlink()
        except FileNotFoundError:
            pass
        except Exception as e:
            print(f"Could not remove partial file {fs['path']}: {e}")

    def _fast_check_abandoned(self, sess):
        """All connections of a session closed. Discard partial files if it never finished."""
        complete = sess["completed"] >= sess["count"]
        if complete or sess["failed"]:
            with self.fast_lock:
                self.fast_sessions.pop(sess["id"], None)
                if complete and not sess["failed"]:
                    self.fast_completed_ids.add(sess["id"])
            if complete and not sess["failed"]:
                elapsed = time.monotonic() - sess["start"]
                summary = f"{format_size(sess['total'])} in {elapsed:.1f} s ({format_speed(sess['total'], elapsed)})"
                self.after(0, self._set_receive_progress, 1.0, f"Transfer Complete — {summary}")
            return

        def later():
            time.sleep(FAST_ABANDON_GRACE)
            if sess["active"] == 0 and sess["completed"] < sess["count"]:
                self._fast_fail(sess)
        threading.Thread(target=later, daemon=True).start()

    def _fast_refuse(self, conn, rfile, view, length, reason):
        """Discard the job body first, then answer ERR (closing with unread data would reset
        the connection and the sender would only see 'connection reset')."""
        left = length
        while left > 0:
            n = rfile.readinto(view[:min(BUFFER_SIZE, left)])
            if not n:
                return
            left -= n
        conn.sendall(f"ERR {reason}\n".encode("utf-8"))

    def handle_fast_connection(self, conn):
        self.active_receive_sockets.append(conn)
        sess = None
        try:
            conn.settimeout(FAST_READ_TIMEOUT)
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            rfile = conn.makefile("rb", buffering=BUFFER_SIZE)
            buffer = bytearray(BUFFER_SIZE)
            view = memoryview(buffer)
            while self.server_running:
                line = rfile.readline(16384)
                if not line:
                    break  # sender finished (or this was just a probe)
                if not line.endswith(b"\n"):
                    raise ConnectionError("bad header")
                h = json.loads(line)
                sid, count, total = str(h["s"]), int(h["c"]), int(h["t"])
                is_join = "j" in h
                length = 0 if is_join else int(h["l"])
                if length < 0:
                    raise ConnectionError("bad range")

                if sess is None:
                    with self.fast_lock:
                        if sid in self.fast_failed_ids:
                            state = "failed"
                        elif sid in self.fast_completed_ids:
                            state = "complete"
                        else:
                            state = "joined"
                            sess = self.fast_sessions.get(sid)
                            if sess is None:
                                sess = {"id": sid, "count": count, "total": total, "files": {},
                                        "received": 0, "completed": 0, "active": 0, "failed": False,
                                        "lock": threading.Lock(), "start": time.monotonic()}
                                self.fast_sessions[sid] = sess
                            sess["active"] += 1
                    if state == "complete" and is_join:
                        conn.sendall(b"OK\n")  # spare connection after everything arrived
                        continue
                    if state != "joined":
                        self._fast_refuse(conn, rfile, view, length,
                                          "transfer aborted" if state == "failed" else "transfer already finished")
                        break
                elif sess["id"] != sid:
                    raise ConnectionError("mixed sessions on one connection")
                if sess["failed"]:
                    self._fast_refuse(conn, rfile, view, length, "transfer aborted")
                    break
                if is_join:
                    conn.sendall(b"OK\n")
                    continue

                index, name, size, offset = int(h["i"]), str(h["n"]), int(h["z"]), int(h["o"])
                if offset < 0 or offset + length > size:
                    raise ConnectionError("bad range")

                with sess["lock"]:
                    # checked under the lock _fast_fail uses, so no file is created after an abort
                    if sess["failed"]:
                        raise ConnectionAbortedError("transfer aborted")
                    fs = sess["files"].get(index)
                    if fs is None:
                        downloads_path = Path.home() / "Downloads"
                        downloads_path.mkdir(parents=True, exist_ok=True)
                        with self.fast_lock:
                            path = self.unique_path(downloads_path, self.sanitize_filename(name))
                            open(path, "wb").close()
                        fs = {"path": path, "size": size, "received": 0, "done": False, "writers": 0}
                        sess["files"][index] = fs
                        self.after(0, self._log, f"↓ Incoming: {path.name} ({(size/1024/1024):.2f} MB)\n")
                    fs["writers"] += 1

                finished = False
                try:
                    self._fast_write_job(rfile, view, sess, fs, offset, length)
                finally:
                    # One locked decision (same lock as _fast_fail): the file is either
                    # finished, or - if the session failed - deleted by its last writer.
                    with sess["lock"]:
                        fs["writers"] -= 1
                        if not sess["failed"] and not fs["done"] and fs["received"] >= fs["size"]:
                            fs["done"] = True
                            sess["completed"] += 1
                            finished = True
                        orphan = sess["failed"] and not fs["done"] and fs["writers"] == 0
                    if orphan:
                        self._delete_partial(fs)  # last writer of an aborted file cleans up

                if finished:
                    self.after(0, self._log, f"✓ Saved: {fs['path'].name}\n")
                elif sess["failed"]:
                    raise ConnectionAbortedError("transfer aborted")
                conn.sendall(b"OK\n")

        except Exception as e:
            if sess is not None:
                self._fast_fail(sess)
            self.after(0, self._log, f"⚠ Error: {e}\n")
        finally:
            hard_close(conn)
            if conn in self.active_receive_sockets:
                self.active_receive_sockets.remove(conn)
            if sess is not None:
                with self.fast_lock:
                    sess["active"] -= 1
                    last = sess["active"] == 0
                if last:
                    self._fast_check_abandoned(sess)

    def _fast_write_job(self, rfile, view, sess, fs, offset, length):
        with open(fs["path"], "r+b") as f:
            f.seek(offset)
            left = length
            while left > 0:
                if not self.server_running or sess["failed"]:
                    raise ConnectionAbortedError("transfer stopped")
                n = rfile.readinto(view[:min(BUFFER_SIZE, left)])
                if not n:
                    raise ConnectionError("connection closed mid-file")
                f.write(view[:n])
                left -= n
                with sess["lock"]:
                    fs["received"] += n
                    sess["received"] += n
                    received, sess_total = sess["received"], sess["total"]
                now = time.monotonic()
                if now - self.rx_last_ui >= UI_UPDATE_INTERVAL:
                    self.rx_last_ui = now
                    progress = received / sess_total if sess_total else 1.0
                    speed = format_speed(received, now - sess["start"])
                    self.after(0, self._set_receive_progress, progress,
                               f"Receiving {fs['path'].name}: {int(progress * 100)}%   •   {speed}")

    def tcp_server(self):
        server_socket = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server_socket.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            server_socket.bind(("0.0.0.0", TCP_PORT))
            server_socket.listen(5)
            server_socket.settimeout(1.0) # Allow checking for server_running flag periodically
        except Exception as e:
            print(f"TCP Bind Error: {e}")
            return

        while self.server_running:
            try:
                client, _ = server_socket.accept()
                threading.Thread(target=self.handle_incoming_file, args=(client,), daemon=True).start()
            except socket.timeout:
                continue # Normal timeout, loop checks self.server_running again
            except Exception as e:
                break
        server_socket.close()

    @staticmethod
    def sanitize_filename(raw):
        """Keep the sender's file name as-is where the OS allows it. Only the folder part is
        dropped (so files can't escape Downloads) and, on Windows, the characters Windows
        forbids are replaced with '_'."""
        name = raw.replace("\\", "/").split("/")[-1]
        name = "".join(c for c in name if c >= " ")
        if os.name == "nt":
            name = "".join("_" if c in '<>:"|?*' else c for c in name).rstrip(" .")
        name = name.strip()
        if not name.strip("."):
            return "received_file"  # empty, "." or ".."
        if len(name) > 200:  # shorten the name but keep the extension
            stem, dot, ext = name.rpartition(".")
            name = (stem[:200 - len(ext) - 1] + "." + ext) if dot and stem and len(ext) <= 20 else name[:200]
        return name

    @staticmethod
    def unique_path(folder, filename):
        """Don't overwrite an existing file: 'photo.jpg' -> 'photo (1).jpg'."""
        path = folder / filename
        stem, suffix = path.stem, path.suffix
        i = 1
        while path.exists():
            path = folder / f"{stem} ({i}){suffix}"
            i += 1
        return path

    def _ui_alive(self, attr):
        return self.server_running and hasattr(self, attr) and getattr(self, attr).winfo_exists()

    def _log(self, text):
        if self._ui_alive("log_box"):
            self.log_box.insert("end", text)

    def _set_receive_progress(self, progress, status):
        if self._ui_alive("receive_progress"):
            self.receive_progress.set(progress)
        if self._ui_alive("lbl_status"):
            self.lbl_status.configure(text=status)

    def handle_incoming_file(self, client_socket):
        self.active_receive_sockets.append(client_socket)
        save_path = None
        complete = False

        try:
            client_socket.settimeout(10.0)

            # Read the header line. Read in chunks (not 1 byte per recv) and keep
            # whatever file data arrived in the same packet.
            buf = b""
            while b"\n" not in buf:
                if not self.server_running:
                    return
                chunk = client_socket.recv(4096)
                if not chunk:
                    return  # sender disconnected (previously this spun forever)
                buf += chunk
                if len(buf) > 8192:
                    return  # not our protocol
            header_bytes, leftover = buf.split(b"\n", 1)

            raw_name, filesize = header_bytes.decode("utf-8", errors="replace").split(SEPARATOR)
            filename = self.sanitize_filename(raw_name)
            filesize = int(filesize)

            self.after(0, self._log, f"↓ Incoming: {filename} ({(filesize/1024/1024):.2f} MB)\n")
            self.after(0, self._set_receive_progress, 0, f"Receiving {filename}: 0%")

            downloads_path = Path.home() / "Downloads"
            downloads_path.mkdir(parents=True, exist_ok=True)
            save_path = self.unique_path(downloads_path, filename)

            received_total = 0
            last_ui = 0.0
            buffer = bytearray(BUFFER_SIZE)
            view = memoryview(buffer)
            with open(save_path, "wb", buffering=BUFFER_SIZE) as f:
                if leftover:
                    leftover = leftover[:filesize]
                    f.write(leftover)
                    received_total += len(leftover)

                while received_total < filesize:
                    if not self.server_running:
                        break  # user clicked Back

                    n = client_socket.recv_into(view, min(BUFFER_SIZE, filesize - received_total))
                    if not n:
                        break
                    f.write(view[:n])
                    received_total += n

                    now = time.monotonic()
                    if now - last_ui >= UI_UPDATE_INTERVAL:
                        last_ui = now
                        progress = received_total / filesize
                        self.after(0, self._set_receive_progress, progress,
                                   f"Receiving {filename}: {int(progress * 100)}%")

            if not self.server_running:
                return
            if received_total < filesize:
                raise ConnectionError("connection closed before the file was complete")

            complete = True
            self.after(0, self._set_receive_progress, 1.0, "Transfer Complete")
            self.after(0, self._log, f"✓ Saved: {save_path.name}\n")

        except Exception as e:
            # Only show errors if we are still actually on the receive screen
            self.after(0, self._log, f"⚠ Error: {e}\n")
        finally:
            try:
                client_socket.close()
            except Exception:
                pass

            # Cleanup partial file if the transfer was aborted or failed
            if not complete and save_path and save_path.exists():
                try:
                    save_path.unlink()
                except Exception:
                    pass

            if client_socket in self.active_receive_sockets:
                self.active_receive_sockets.remove(client_socket)

if __name__ == "__main__":
    app = SeamlessApp()
    app.mainloop()
