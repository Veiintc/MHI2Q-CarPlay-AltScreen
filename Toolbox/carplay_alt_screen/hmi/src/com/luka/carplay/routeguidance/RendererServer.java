/*
 * RendererServer - non-blocking TCP server for the maneuver_render process (port 19800).
 *
 * Topology: Java is the long-lived server; the framework-owned maneuver_render
 * connects as a restartable client. We open the listen socket once and a dedicated background
 * thread accepts connections forever — caller (BAPBridge) never blocks.
 *
 * Lifecycle:
 *   - connect() opens the listen socket + starts accept thread.  Returns
 *     immediately whether the renderer is up or not.
 *   - Accept thread loops accept() forever, replacing the current socket
 *     when a new connection comes in.  If carplay_monitor.sh restarts the
 *     renderer, it just reconnects and we pick up the new socket.
 *   - sendXxx() returns false if no current connection — caller (BAPBridge)
 *     counts failures to drop the view and wait for a reconnect; Java never
 *     kills or starts the renderer.
 *   - disconnect() stops the accept thread + closes everything.
 *
 * No timing dependencies, no blocking accepts, no Thread.sleep hacks.
 *
 * Sends 48-byte cr_cmd_t packets matching maneuver_render/protocol.h.
 * All methods are non-fatal (swallow exceptions, log only).
 *
 * Java 1.4 / Foundation 1.1 (no generics, no autoboxing, no enhanced for).
 *
 * Copyright (c) 2026 LuKa (@LuKa_dev)
 */
package com.luka.carplay.routeguidance;

import com.luka.carplay.cluster.ClusterLayerController;
import com.luka.carplay.framework.ElapsedClock;
import java.io.UnsupportedEncodingException;

import com.luka.carplay.framework.Log;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

public class RendererServer {

    private static final String TAG = "RendererServer";
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 19800;
    private final int port;
    public RendererServer() { this(PORT); }
    RendererServer(int port) { this.port = port; }
    private static final int PKT_SIZE = 48;
    private static final int WRITE_QUEUE_CAPACITY = 32;

    /* Read timeout on the accepted renderer socket.  Renderer sends
     * EVT_HEARTBEAT (cmd=0x80) every 1 s; if no inbound for 5 s,
     * read throws SocketTimeoutException and we drop the dead client.
     * Catches force-killed renderer whose TCP state lingers. */
    private static final int SOCKET_READ_TIMEOUT_MS = 5000;
    private static final byte EVT_HEARTBEAT   = (byte) 0x80;
    private static final byte EVT_READY       = (byte) 0x81;
    private static final byte EVT_FRAME_READY = (byte) 0x82;
    private static final byte EVT_FRAME_CLEARED = (byte) 0x83;

    /* Command IDs used by this always-on client protocol. */
    private static final byte CMD_MANEUVER    = 0x01;
    private static final byte CMD_PROGRESS    = 0x06;
    private static final byte CMD_VISIBLE_AREA = 0x08;
    private static final byte CMD_CLEAR       = 0x07;
    private static final byte CMD_LANES_BEGIN = 0x0c;
    private static final byte CMD_LANES_LANE = 0x0d;
    private static final byte CMD_LANES_COMMIT = 0x0e;
    private int laneToken;

    /* CMD_MANEUVER flags */
    private static final byte MAN_FLAG_SET_PERSP = 0x01;
    private static final byte MAN_FLAG_PROGRESS  = 0x02;
    private static final byte MAN_FLAG_BAP_GEOMETRY = 0x04;
    private static final byte MAN_FLAG_REFRESH = 0x08;
    private static final byte MAN_FLAG_SNAP_TO_ROAD = 0x10;

    private final Object lock = new Object();
    private final Object writeLock = new Object();
    private ServerSocket server;
    private Socket sock;             /* protected by lock */
    private OutputStream out;        /* protected by lock */
    private Thread acceptThread;
    private Thread writerThread;
    private volatile boolean running;
    private volatile int lifecycleGeneration;
    private volatile boolean rendererReady;
    private volatile boolean frameReady;
    /* True from enqueueing CMD_CLEAR until the renderer processes it and returns
     * EVT_FRAME_CLEARED.  Any older FRAME_READY received in this interval belongs
     * to pre-clear pixels and must not expose ctx80. */
    private volatile boolean clearPending;
    private int pendingClears; /* queued or sent CLEARs awaiting their ordered ACKs */

    /* True once we've successfully accepted at least one renderer
     * connection.  Lets the caller distinguish "still starting up,
     * sends are expected to fail" vs "had a working renderer that
     * just died, drop the view until it reconnects". */
    private volatile boolean everConnected;
    private volatile StateListener stateListener;
    private long lastBindFailureLogMs;
    private int suppressedBindFailures;
    private int connectionGeneration;
    private boolean haveVisibleArea;
    private int visibleX, visibleY, visibleW, visibleH;

    private static final class PendingWrite {
        byte[] packet;
        int generation;
        boolean clear;
    }

    private final PendingWrite[] writeQueue = new PendingWrite[WRITE_QUEUE_CAPACITY];
    private int writeHead;
    private int writeTail;
    private int writeCount;

    /** Edge notification only. The listener must not block the socket threads. */
    public interface StateListener {
        void onRendererStateChanged(String reason);
    }

    public void setStateListener(StateListener listener) {
        stateListener = listener;
    }

    /**
     * Open the listen socket and start the background accept thread.
     * Non-blocking — returns immediately whether the renderer is up
     * or not.  Method name kept for BAPBridge call-site compatibility.
     */
    public boolean connect() {
        synchronized (lock) {
            if (server != null && !server.isClosed()) {
                if (acceptThread != null && acceptThread.isAlive() && writerThread != null && writerThread.isAlive()) return true;
                failRun(server, lifecycleGeneration, "dead-worker", null);
            }
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(HOST, port));
                server = ss;
                running = true;
                Log.i(TAG, "listening on " + HOST + ":" + port);
            } catch (IOException e) {
                if (ss != null) try { ss.close(); } catch (IOException closeError) { }
                logBindFailure(e);
                return false;
            }

            final int lifecycle = ++lifecycleGeneration;
            final ServerSocket ownedServer = server;
            try {
            acceptThread = new Thread(new Runnable() {
                public void run() {
                    try { acceptLoop(ownedServer, lifecycle); }
                    catch (Throwable t) { transportWarning("accept worker failed", t); }
                    finally { failRun(ownedServer, lifecycle, "accept-exit", null); }
                }
            }, "RendererServer-Accept");
            acceptThread.setDaemon(true);
            try { acceptThread.start(); } catch (Throwable t) { failRun(ownedServer, lifecycle, "accept-start", t); return false; }

            writerThread = new Thread(new Runnable() {
                public void run() {
                    try { writerLoop(lifecycle); }
                    catch (Throwable t) { transportWarning("writer worker failed", t); }
                    finally { failRun(ownedServer, lifecycle, "writer-exit", null); }
                }
            }, "RendererServer-Write");
            writerThread.setDaemon(true);
            try { writerThread.start(); } catch (Throwable t) { failRun(ownedServer, lifecycle, "writer-start", t); return false; }
            } catch (Throwable t) { failRun(ownedServer, lifecycle, "worker-construction", t); return false; }
        }
        return true;
    }

    /** Presentation recovery may call connect every 500 ms while another owner has :19800.
     * Close every failed socket above and emit at most one warning per 10 seconds. */
    private void logBindFailure(IOException e) {
        long now = System.currentTimeMillis();
        if (lastBindFailureLogMs == 0 || now - lastBindFailureLogMs >= 10000L) {
            String suffix = suppressedBindFailures > 0
                ? " (" + suppressedBindFailures + " repeats suppressed)" : "";
            Log.w(TAG, "bind failed: " + e.getMessage() + suffix);
            lastBindFailureLogMs = now;
            suppressedBindFailures = 0;
        } else {
            suppressedBindFailures++;
        }
    }

    /**
     * Accept loop running on a dedicated thread.  Each accept replaces
     * any current socket, so renderer respawn -> new accept -> we
     * automatically pick up the new connection.
     */
    private long lastTransportWarning;
    private void transportWarning(String message, Throwable t) {
        long now = com.luka.carplay.framework.ElapsedClock.nowMs();
        synchronized (lock) {
            if (lastTransportWarning != 0L && now >= lastTransportWarning && now - lastTransportWarning < 10000L) return;
            lastTransportWarning = now;
        }
        try { Log.w(TAG, message + ": " + t); } catch (Throwable ignored) { }
    }

    private void failRun(ServerSocket owned, int lifecycle, String reason, Throwable failure) {
        boolean changed = false;
        synchronized (lock) {
            if (server != owned || lifecycleGeneration != lifecycle) return;
            running = false;
            ++lifecycleGeneration;
            closeClientLocked();
            try { owned.close(); } catch (Throwable ignored) { }
            server = null;
            acceptThread = null;
            writerThread = null;
            lock.notifyAll();
            synchronized (writeLock) { writeLock.notifyAll(); }
            changed = true;
        }
        if (failure != null) transportWarning(reason, failure);
        if (changed) notifyStateChanged(reason);
    }

    private boolean isCurrentRun(int lifecycle) {
        return running && lifecycleGeneration == lifecycle;
    }
    /** V4.1 reconstructed acceptLoop behavior.
     * Parameters: ServerSocket,int. Returns: as declared; void methods update module state.
     */
private void acceptLoop(ServerSocket var1, int var2) {
      int var3 = 200;

      while (this.isCurrentRun(var2) && var1 != null && !var1.isClosed()) {
         try {
            final Socket var4 = var1.accept();
            var3 = 200;

            try {
               var4.setTcpNoDelay(true);
               var4.setSoTimeout(5000);
               OutputStream var18 = var4.getOutputStream();
               final InputStream var6 = var4.getInputStream();
               synchronized (this.lock) {
                  if (!this.isCurrentRun(var2) || this.server != var1) {
                     var4.close();
                     break;
                  }

                  if (this.sock != null) {
                     try {
                        this.sock.close();
                     } catch (Exception var13) {
                     }
                  }

                  this.sock = var4;
                  this.out = var18;
                  this.connectionGeneration++;
                  this.clearWriteQueue();
                  this.everConnected = true;
                  this.rendererReady = false;
                  this.frameReady = false;
                  this.clearPending = false;
                  this.lock.notifyAll();
               }

               Log.i("RendererServer", "renderer connected from " + var4.getInetAddress() + ":" + var4.getPort());
               this.notifyStateChanged("connected");
               dayNightPeer = this;
               int var19 = MapDayNight.state();
               if (var19 != 0) {
                  this.sendDayNight(var19);
               }

               Thread var8 = new Thread(new Runnable() { public void run() { RendererServer.this.readerLoop(var4, var6); } }, "RendererServer-Read");
               var8.setDaemon(true);
               var8.start();
            } catch (Throwable var16) {
               this.transportWarning("accepted socket setup failed", var16);

               try {
                  var4.close();
               } catch (Exception var12) {
               }
            }
         } catch (IOException var17) {
            if (this.isCurrentRun(var2)) {
               this.transportWarning("accept failed; retry delayed", var17);
            }

            synchronized (this.lock) {
               if (!this.isCurrentRun(var2) || this.server != var1 || var1.isClosed()) {
                  break;
               }
            }

            try {
               Thread.sleep(var3);
            } catch (InterruptedException var11) {
               Thread.currentThread().interrupt();
               return;
            }

            if (var3 < 2000) {
               var3 = Math.min(2000, var3 * 2);
            }
         }
      }

      Log.i("RendererServer", "accept thread exiting");
   }


    /** The only thread allowed to perform the potentially blocking Java socket
     * write. BAP/HMI callers merely enqueue one fixed packet and return. */
    private void writerLoop(int lifecycle) {
        while (true) {
            PendingWrite pending;
            synchronized (writeLock) {
                while (isCurrentRun(lifecycle) && writeCount == 0) {
                    try { writeLock.wait(); } catch (InterruptedException e) { }
                }
                if (!isCurrentRun(lifecycle)) break;
                pending = writeQueue[writeHead];
                writeQueue[writeHead] = null;
                writeHead = (writeHead + 1) % WRITE_QUEUE_CAPACITY;
                writeCount--;
            }

            OutputStream ownedOut;
            synchronized (lock) {
                if (!isCurrentRun(lifecycle) || out == null || pending == null ||
                        pending.generation != connectionGeneration) {
                    continue;
                }
                ownedOut = out;
            }

            try {
                ownedOut.write(pending.packet);
                ownedOut.flush();
            } catch (Exception e) {
                Log.w(TAG, "Writer failed: " + e.getMessage());
                boolean lostCurrent = false;
                synchronized (lock) {
                    if (out == ownedOut) {
                        closeClientLocked();
                        lostCurrent = true;
                    }
                }
                if (lostCurrent) notifyStateChanged("send-failed");
            }
        }
        Log.i(TAG, "writer thread exiting");
    }

    private void clearWriteQueue() {
        synchronized (writeLock) {
            haveVisibleArea = false;
            for (int i = 0; i < WRITE_QUEUE_CAPACITY; i++) writeQueue[i] = null;
            writeHead = 0;
            writeTail = 0;
            writeCount = 0;
            pendingClears = 0;
            clearPending = false;
            writeLock.notifyAll();
        }
    }
    /** V4.1 reconstructed readerLoop behavior.
     * Parameters: Socket,InputStream. Returns: as declared; void methods update module state.
     */
private void readerLoop(Socket var1, InputStream var2) {
      byte[] var3 = new byte[48];

      try {
         while (this.running) {
            int var4 = 0;

            while (var4 < 48) {
               int var5 = var2.read(var3, var4, 48 - var4);
               if (var5 < 0) {
                  throw new IOException("EOF");
               }

               var4 += var5;
            }

            if (var3[0] == -124) {
               this.handleRgiLayout(var1, var3);
            } else {
               this.handleRendererEvent(var1, var3[0]);
            }
         }
      } catch (IOException var17) {
         if (this.running) {
            Log.i("RendererServer", "reader exit: " + var17.getClass().getName() + (var17.getMessage() == null ? "" : " " + var17.getMessage()));
         }
      } finally {
         boolean var8 = false;
         synchronized (this.lock) {
            if (this.sock == var1) {
               this.closeClientLocked();
               var8 = true;
            }
         }

         if (var8) {
            this.notifyStateChanged("disconnected");
         }
      }
   }


    private void notifyStateChanged(String reason) {
        StateListener l = stateListener;
        if (l == null) return;
        try {
            l.onRendererStateChanged(reason);
        } catch (Throwable t) {
            Log.w(TAG, "state listener failed: " + t.getMessage());
        }
    }

    private void handleRendererEvent(Socket owned, byte event) {
        boolean changed = false;
        String reason = null;
        synchronized (lock) {
            if (sock != owned) return;
            if (event == EVT_READY) {
                changed = !rendererReady;
                rendererReady = true;
                lock.notifyAll();
                reason = "ready";
            } else if (event == EVT_FRAME_READY) {
                rendererReady = true;
                if (!clearPending) {
                    changed = !frameReady;
                    frameReady = true;
                    lock.notifyAll();
                    reason = "frame-ready";
                }
            } else if (event == EVT_FRAME_CLEARED) {
                changed = clearPending || frameReady;
                if (pendingClears > 0) --pendingClears;
                clearPending = pendingClears > 0;
                frameReady = false;
                lock.notifyAll();
                reason = "frame-cleared";
            }
        }
        if (changed) {
            Log.i(TAG, "renderer " + reason);
            notifyStateChanged(reason);
        }
    }

    /**
     * Lightweight teardown: drop the accepted client socket, keeping the server listen socket
     * open. Does NOT shut down the renderer; its CarPlay supervisor owns that lifecycle. The
     * renderer sees the peer close, blanks itself and reconnects. Call on route stop/link loss.
     */
    public void disconnectClient() {
        boolean changed;
        synchronized (lock) {
            changed = sock != null || rendererReady || frameReady || clearPending;
            closeClientLocked();
            /* everConnected stays true — within this session we've already
             * had a working renderer; later send failures still count as
             * a lost renderer, not start-up. */
        }
        if (changed) notifyStateChanged("disconnect-request");
    }
    /** V4.1 reconstructed dispose behavior.
     * Parameters: none. Returns: as declared; void methods update module state.
     */
public void dispose() {
      Thread var1;
      Thread var2;
      synchronized (this.lock) {
         this.running = false;
         this.lifecycleGeneration++;
         this.everConnected = false;
         this.closeClientLocked();
         if (this.server != null) {
            try {
               this.server.close();
            } catch (Exception var8) {
            }

            this.server = null;
         }

         this.clearWriteQueue();
         var1 = this.acceptThread;
         this.acceptThread = null;
         var2 = this.writerThread;
         this.writerThread = null;
      }

      if (var1 != null && var1 != Thread.currentThread()) {
         try {
            var1.join(500L);
         } catch (InterruptedException var7) {
            Thread.currentThread().interrupt();
         }
      }

      if (var2 != null && var2 != Thread.currentThread()) {
         try {
            var2.join(500L);
         } catch (InterruptedException var6) {
            Thread.currentThread().interrupt();
         }
      }

      if (dayNightPeer == this) {
         dayNightPeer = null;
      }

      this.notifyStateChanged("disposed");
   }


    private void closeClientLocked() {
        if (out != null) {
            try { out.close(); } catch (Exception e) {}
            out = null;
        }
        if (sock != null) {
            try { sock.close(); } catch (Exception e) {}
            sock = null;
        }
        connectionGeneration++;
        clearWriteQueue();
        rendererReady = false;
        frameReady = false;
        clearPending = false;
        lock.notifyAll();
    }

    public boolean isConnected() {
        synchronized (lock) {
            return sock != null && !sock.isClosed() && out != null;
        }
    }

    /** True only after the current renderer peer sent EVT_READY. */
    public boolean isReady() {
        synchronized (lock) {
            return sock != null && !sock.isClosed() && out != null && rendererReady;
        }
    }

    /** True only for the currently connected renderer after it has acknowledged a real swap. */
    public boolean isFrameReady() {
        synchronized (lock) {
            return sock != null && !sock.isClosed() && out != null
                && frameReady && !clearPending;
        }
    }

    /**
     * True once the renderer has successfully connected at least once
     * during the current connect()/disconnect() lifecycle.  Caller uses
     * this to distinguish "still starting up" (sends fail naturally)
     * from "had a connection that died" (drop the view, wait for reconnect).
     */
    public boolean everConnected() {
        return everConnected;
    }

    /**
     * Send CMD_MANEUVER — push a new maneuver with transition.
     *
     * @param icon           ICON_* constant (0-9)
     * @param direction      -1=left, 0=center, +1=right
     * @param exitAngle      signed degrees
     * @param drivingSide    0=RHT, 1=LHT
     * @param junctionAngles signed degree array (may be null)
     * @param remainingLevel  remaining segments 0-16 (16=far, 0=at maneuver)
     * @param progressMode   legacy progress mode; blink phases use sendBapProgressManeuver
     * @param perspective    0=2D, 1=3D after transition (-1=don't change)
     */
    public boolean sendManeuver(int icon, int direction, int exitAngle,
                                int drivingSide, int[] junctionAngles,
                                int remainingLevel, int progressMode,
                                int perspective) {
        return sendManeuverPacket(icon, direction, exitAngle, drivingSide, junctionAngles,
            remainingLevel, progressMode, perspective, false, false, false, -1);
    }

    public static final int PROGRESS_OFF=0, PROGRESS_FILL=1,
        PROGRESS_BLINK_LOW=2, PROGRESS_BLINK_HIGH=3;
    private static final int PROGRESS_FLAG=0x20;

    /** Same legacy packet, with an explicit progress snapshot in unused byte 42. */
    public boolean sendBapProgressManeuver(int icon, int direction, int exitAngle,
            int drivingSide, int[] junctionAngles, int level, int mode, int perspective,
            boolean refresh, boolean snapToRoad, int progressState) {
        return sendManeuverPacket(icon,direction,exitAngle,drivingSide,junctionAngles,
            level,mode,perspective,true,refresh,snapToRoad,progressState);
    }

    /** Raw lane guidance is an independent snapshot, never maneuver geometry. */
    boolean sendLaneGuidance(LaneGuidanceSnapshot lanes) {
        synchronized (lock) {
            if (++laneToken == 0) ++laneToken;
            return sendPacket(lanePacket(lanes, laneToken));
        }
    }
    static byte[] lanePacket(LaneGuidanceSnapshot lanes, int token) {
        byte[] batch = new byte[(lanes.count + 2) * PKT_SIZE];
        batch[0] = CMD_LANES_BEGIN; putLaneInt(batch, 2, token);
        batch[6] = (byte)lanes.count; batch[7] = (byte)(lanes.complete ? 1 : 0);
        batch[8] = (byte)(lanes.showing ? 1 : 0); putLaneInt(batch, 10, lanes.eventIndex);
        for (int i = 0; i < lanes.count; ++i) {
            int p = (i + 1) * PKT_SIZE;
            batch[p] = CMD_LANES_LANE; putLaneInt(batch, p + 2, token);
            batch[p + 6] = (byte)i; putLaneShort(batch, p + 7, lanes.positions[i]);
            batch[p + 9] = (byte)lanes.status[i]; batch[p + 10] = (byte)lanes.angles[i].length;
            putLaneShort(batch, p + 11, lanes.primary[i]);
            for (int j = 0; j < lanes.angles[i].length; ++j)
                putLaneShort(batch, p + 13 + j * 2, lanes.angles[i][j]);
        }
        int end = (lanes.count + 1) * PKT_SIZE;
        batch[end] = CMD_LANES_COMMIT; putLaneInt(batch, end + 2, token);
        return batch; // One writer queue entry: records cannot interleave.
    }
    private static void putLaneInt(byte[] b, int p, int v) {
        b[p]=(byte)(v>>>24); b[p+1]=(byte)(v>>>16); b[p+2]=(byte)(v>>>8); b[p+3]=(byte)v;
    }
    private static void putLaneShort(byte[] b, int p, int v) { b[p]=(byte)(v>>>8); b[p+1]=(byte)v; }

    private boolean sendManeuverPacket(int icon, int direction, int exitAngle,
                                      int drivingSide, int[] junctionAngles,
                                      int remainingLevel, int progressMode,
                                      int perspective, boolean bapGeometry, boolean refresh, boolean snapToRoad, int progressState) {
        byte[] pkt = new byte[PKT_SIZE];
        pkt[0] = CMD_MANEUVER;
        byte flags = 0;
        if (bapGeometry) flags |= MAN_FLAG_BAP_GEOMETRY;
        if (refresh) flags |= MAN_FLAG_REFRESH;
        if (snapToRoad) flags |= MAN_FLAG_SNAP_TO_ROAD;
        if (progressMode > 0 || progressState >= 0) flags |= MAN_FLAG_PROGRESS;
        if (progressState >= 0) {
            flags |= PROGRESS_FLAG;
            pkt[44]=(byte)progressState;
        }
        if (perspective >= 0)  flags |= MAN_FLAG_SET_PERSP;
        pkt[1] = flags;

        /* payload[0]: icon */
        pkt[2] = (byte) (icon & 0xFF);
        /* payload[1]: direction (signed) */
        pkt[3] = (byte) direction;
        /* payload[2..3]: exit_angle (big-endian i16) */
        pkt[4] = (byte) ((exitAngle >> 8) & 0xFF);
        pkt[5] = (byte) (exitAngle & 0xFF);
        /* payload[4]: driving_side */
        pkt[6] = (byte) (drivingSide & 0xFF);
        /* payload[5]: junction_count */
        int jCount = 0;
        if (junctionAngles != null) {
            jCount = junctionAngles.length;
            if (jCount > 18) jCount = 18;  /* max 18: payload[6..41], keeps [42..45] for phase/perspective/progress */
        }
        pkt[7] = (byte) (jCount & 0xFF);
        /* payload[6..41]: junction_angles (big-endian i16 each) */
        for (int i = 0; i < jCount; i++) {
            int off = 8 + i * 2;
            int a = junctionAngles[i];
            pkt[off]     = (byte) ((a >> 8) & 0xFF);
            pkt[off + 1] = (byte) (a & 0xFF);
        }

        /* perspective in payload[43] when flag set */
        if (perspective >= 0) {
            pkt[45] = (byte) (perspective & 0xFF);
        }
        /* remaining progress in payload[44..45] when flag set */
        if (progressMode > 0 || progressState >= 0) {
            pkt[46] = (byte) (remainingLevel & 0xFF);
            pkt[47] = (byte) (progressMode & 0xFF);
        }

        return sendPacket(pkt);
    }

    /** Arrow progress; state -1 preserves legacy unmarked packets for old clients. */
    public boolean sendProgress(int level, int mode, int progressState) {
        byte[] pkt = new byte[PKT_SIZE];
        pkt[0] = CMD_PROGRESS;
        if(progressState >= 0) { pkt[1]=(byte)PROGRESS_FLAG; pkt[4]=(byte)progressState; }
        pkt[2] = (byte) (level & 0xFF);   /* payload[0] = level */
        pkt[3] = (byte) (mode & 0xFF);    /* payload[1] = mode */
        return sendPacket(pkt);
    }

    /** Send CMD_CLEAR — blank the popup (route/CarPlay off) WITHOUT killing the renderer. */
    public boolean sendClear() {
        byte[] pkt = new byte[PKT_SIZE];
        pkt[0] = CMD_CLEAR;
        return sendPacket(pkt, true);
    }

    /** Stage/layout updates are independent of the current maneuver and distance.
     * Cache only a successful enqueue; reconnect always replays the visible area. */
    public boolean sendVisibleArea(int x, int y, int w, int h) {
        synchronized (lock) {
            if (haveVisibleArea && visibleX == x && visibleY == y && visibleW == w && visibleH == h)
                return true;
            byte[] pkt = new byte[PKT_SIZE];
            pkt[0] = CMD_VISIBLE_AREA;
            int[] values = new int[]{x, y, w, h};
            for (int i = 0; i < 4; i++) {
                if (values[i] < 0 || values[i] > 65535) return false;
                pkt[2 + 2*i] = (byte)(values[i] >>> 8);
                pkt[3 + 2*i] = (byte)values[i];
            }
            if (!sendPacket(pkt)) return false;
            visibleX = x; visibleY = y; visibleW = w; visibleH = h;
            haveVisibleArea = true;
            return true;
        }
    }

    /**
     * Non-blocking send.  Returns false if no current connection or
     * queue is full. Accepted maneuvers remain queued until written or the
     * connection is lost, which wakes the shared RGI snapshot replay.
     */
    private boolean sendPacket(byte[] pkt) {
        return sendPacket(pkt, false);
    }

    /** writeLock held. Preserve the order of every retained command. */
    private void removePendingWrite(int offset) {
        for (int i = offset; i + 1 < writeCount; i++)
            writeQueue[(writeHead + i) % WRITE_QUEUE_CAPACITY] =
                writeQueue[(writeHead + i + 1) % WRITE_QUEUE_CAPACITY];
        writeTail = (writeTail + WRITE_QUEUE_CAPACITY - 1) % WRITE_QUEUE_CAPACITY;
        writeQueue[writeTail] = null;
        writeCount--;
    }
    /** V4.1 reconstructed sendPacket behavior.
     * Parameters: byte[],boolean. Returns: as declared; void methods update module state.
     */
private boolean sendPacket(byte[] var1, boolean var2) {
      synchronized (this.lock) {
         if (this.running && this.out != null) {
            synchronized (this.writeLock) {
               RendererServer.PendingWrite var5 = new RendererServer.PendingWrite();
               var5.packet = var1;
               var5.generation = this.connectionGeneration;
               var5.clear = var2;
               if (var1[0] == 8 || var1[0] == 12 || var1[0] == 18) {
                  for (int var6 = 0; var6 < this.writeCount; var6++) {
                     if (this.writeQueue[(this.writeHead + var6) % 32].packet[0] == var1[0]) {
                        this.removePendingWrite(var6);
                        break;
                     }
                  }
               }

               if (var1[0] == 6) {
                  for (int var14 = this.writeCount - 1; var14 >= 0; var14--) {
                     byte var7 = this.writeQueue[(this.writeHead + var14) % 32].packet[0];
                     if (var7 == 1 || var7 == 7) {
                        break;
                     }

                     if (var7 == 6) {
                        this.removePendingWrite(var14);
                        break;
                     }
                  }
               }

               if (this.writeCount == 32) {
                  int var15 = -1;
                  boolean var16 = var1[0] == 1 || var1[0] == 7 || var1[0] == 6;

                  for (int var8 = this.writeCount - 1; var8 >= 0; var8--) {
                     byte var9 = this.writeQueue[(this.writeHead + var8) % 32].packet[0];
                     if (var9 == 6 && var16) {
                        var15 = var8;
                     }

                     if (var9 == 1 || var9 == 7) {
                        var16 = true;
                     }
                  }

                  if (var15 < 0) {
                     return false;
                  }

                  this.removePendingWrite(var15);
               }

               if (var2) {
                  this.frameReady = false;
                  this.pendingClears++;
                  this.clearPending = true;
                  this.lock.notifyAll();
               }

               this.writeQueue[this.writeTail] = var5;
               this.writeTail = (this.writeTail + 1) % 32;
               this.writeCount++;
               this.writeLock.notifyAll();
            }

            return true;
         } else {
            return false;
         }
      }
   }



   private static final byte EVT_RGI_LAYOUT = -124;

   private static final byte CMD_RGI_FIELDS = 16;

   private static final byte CMD_RGI_TEXT = 17;

   private static final byte CMD_DAYNIGHT = 18;

   private static volatile RendererServer dayNightPeer;

   private static final int RGI_TEXT_CHUNK = 40;

   private static final int RGI_TEXT_MAX = 191;

   public static final int RGI_FIELD_ACTION = 3;

   public static final int RGI_FIELD_NEXT_ROAD = 4;

    /** V4.1 reconstructed handleRgiLayout behavior.
     * Parameters: Socket,byte[]. Returns: as declared; void methods update module state.
     */
private void handleRgiLayout(Socket var1, byte[] var2) {
      synchronized (this.lock) {
         if (this.sock != var1) {
            return;
         }
      }

      int var12 = var2[2] & 255;
      ClusterLayerController.setRendererPackStatus(var2[27] & 255);
      if (var12 != 2) {
         ClusterLayerController.setGlassLayout(0, 0, null, null, null);
      } else {
         int var4 = (var2[3] & 255) << 8 | var2[4] & 255;
         int var5 = (var2[5] & 255) << 8 | var2[6] & 255;
         int[] var6 = new int[4];
         int[] var7 = new int[4];
         int[] var8 = new int[4];

         for (int var9 = 0; var9 < 4; var9++) {
            int var10 = 7 + var9 * 5;
            var6[var9] = var2[var10] & 255;
            var7[var9] = (short)((var2[var10 + 1] & 255) << 8 | var2[var10 + 2] & 255);
            var8[var9] = (short)((var2[var10 + 3] & 255) << 8 | var2[var10 + 4] & 255);
         }

         ClusterLayerController.setGlassLayout(var4, var5, var6, var7, var8);
      }

      this.notifyStateChanged("rgi-layout");
   }


    /** V4.1 reconstructed sendRgiFields behavior.
     * Parameters: long,long,int,long,int,int. Returns: as declared; void methods update module state.
     */
public boolean sendRgiFields(long var1, long var3, int var5, long var6, int var8, int var9) {
      return this.sendRgiFields(var1, var3, var5, var6, var8, var9, 0, 0, 0);
   }


    /** V4.1 reconstructed sendRgiFields behavior.
     * Parameters: long,long,int,long,int,int,int,int,int. Returns: as declared; void methods update module state.
     */
public boolean sendRgiFields(long var1, long var3, int var5, long var6, int var8, int var9, int var10, int var11, int var12) {
      byte[] var13 = new byte[48];
      var13[0] = 16;
      putU32(var13, 2, var1);
      putU32(var13, 6, var3);
      var13[10] = (byte)(var5 >>> 8 & 0xFF);
      var13[11] = (byte)(var5 & 0xFF);
      putU32(var13, 12, var6);
      var13[16] = (byte)(var8 & 0xFF);
      var13[17] = (byte)(var9 & 0xFF);
      var13[18] = (byte)(var10 & 0xFF);
      var13[19] = (byte)var11;
      var13[20] = (byte)(var12 >>> 8 & 0xFF);
      var13[21] = (byte)(var12 & 0xFF);
      return this.sendPacket(var13);
   }


    /** V4.1 reconstructed utf8Within behavior.
     * Parameters: String,int. Returns: as declared; void methods update module state.
     */
static byte[] utf8Within(String var0, int var1) {
      if (var0 == null) {
         return new byte[0];
      } else {
         try {
            byte[] var2 = var0.getBytes("UTF-8");
            if (var2.length <= var1) {
               return var2;
            } else {
               int var3 = var1;

               while (var3 > 0 && (var2[var3] & 192) == 128) {
                  var3--;
               }

               byte[] var4 = new byte[var3];
               System.arraycopy(var2, 0, var4, 0, var3);
               return var4;
            }
         } catch (UnsupportedEncodingException var5) {
            return new byte[0];
         }
      }
   }


    /** V4.1 reconstructed sendRgiText behavior.
     * Parameters: int,String. Returns: as declared; void methods update module state.
     */
public boolean sendRgiText(int var1, String var2) {
      byte[] var3 = utf8Within(var2, 191);
      int var4 = 0;

      do {
         int var5 = var3.length - var4;
         if (var5 > 40) {
            var5 = 40;
         }

         byte[] var6 = new byte[48];
         var6[0] = 17;
         var6[2] = (byte)var1;
         var6[3] = (byte)(var3.length >>> 8 & 0xFF);
         var6[4] = (byte)(var3.length & 0xFF);
         var6[5] = (byte)(var4 >>> 8 & 0xFF);
         var6[6] = (byte)(var4 & 0xFF);
         var6[7] = (byte)var5;
         System.arraycopy(var3, var4, var6, 8, var5);
         if (!this.sendPacket(var6)) {
            return false;
         }

         var4 += var5;
      } while (var4 < var3.length);

      return true;
   }


    /** V4.1 reconstructed putU32 behavior.
     * Parameters: byte[],int,long. Returns: as declared; void methods update module state.
     */
private static void putU32(byte[] var0, int var1, long var2) {
      var0[var1] = (byte)(var2 >>> 24 & 255L);
      var0[var1 + 1] = (byte)(var2 >>> 16 & 255L);
      var0[var1 + 2] = (byte)(var2 >>> 8 & 255L);
      var0[var1 + 3] = (byte)(var2 & 255L);
   }


    /** V4.1 reconstructed dayNightChanged behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
public static boolean dayNightChanged(int var0) {
      RendererServer var1 = dayNightPeer;
      return var1 == null || !var1.isConnected() || var1.sendDayNight(var0);
   }


    /** V4.1 reconstructed sendDayNight behavior.
     * Parameters: int. Returns: as declared; void methods update module state.
     */
private boolean sendDayNight(int var1) {
      byte[] var2 = new byte[48];
      var2[0] = 18;
      var2[2] = (byte)var1;
      return this.sendPacket(var2);
   }

}
