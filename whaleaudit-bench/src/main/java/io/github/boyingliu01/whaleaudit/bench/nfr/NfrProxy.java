package io.github.boyingliu01.whaleaudit.bench.nfr;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

/**
 * 本机 TCP 延迟代理：给每方向加固定单程延迟，用于模拟目标库的公网/跨机房 RTT。
 *
 * <p>为什么不用 {@code tc netem}：压测机是 Windows，WSL 里的容器网络已经过一层 NAT，
 * 再叠加 netem 会让「注入值」与「实际 RTT」不可核对。用户态代理两端都在本机，
 * 注入值可在结果文件里原样记录，且不要求管理员权限。</p>
 */
final class NfrProxy implements Closeable {

    private final ServerSocket server;
    private final String targetHost;
    private final int targetPort;
    private final long oneWayDelayMillis;
    private final List<Socket> sockets = Collections.synchronizedList(new ArrayList<Socket>());
    private volatile boolean closed;

    private NfrProxy(ServerSocket server, String targetHost, int targetPort, long oneWayDelayMillis) {
        this.server = server;
        this.targetHost = targetHost;
        this.targetPort = targetPort;
        this.oneWayDelayMillis = oneWayDelayMillis;
    }

    /** @param rttMillis 目标往返时延；每方向取一半。0 表示不代理。 */
    static NfrProxy start(String targetHost, int targetPort, long rttMillis) throws IOException {
        // PMD 的 CloseResource 只认写在违规同一行的豁免标记：以下每个套接字都登记进 sockets，
        // 由 close() 或转发线程的 finally 释放
        ServerSocket server = new ServerSocket(0, 64, InetAddress.getByName(NfrOptions.LOOPBACK)); // NOPMD CloseResource 连接集合生命周期归 close() 与 finally
        NfrProxy proxy = new NfrProxy(server, targetHost, targetPort, Math.max(1L, rttMillis / 2L));
        Thread acceptor = new Thread(proxy::acceptLoop, "nfr-proxy-accept");
        acceptor.setDaemon(true);
        acceptor.start();
        return proxy;
    }

    int port() {
        return server.getLocalPort();
    }

    // 基准链路全程走本机回环，且库侧连接串本身就是 useSSL=false：注入的单程延迟必须与记录值
    // 一致，加 TLS 会引入握手与加密开销，测到的就不再是组件的固定开销。
    @SuppressFBWarnings(value = "UNENCRYPTED_SOCKET", justification = "本机回环压测链路，明文是刻意的测量条件")
    private void acceptLoop() {
        while (!closed) {
            try {
                Socket client = server.accept(); // NOPMD CloseResource 由 close() 与转发线程 finally 释放
                Socket target = new Socket(targetHost, targetPort); // NOPMD CloseResource 同上
                sockets.add(client);
                sockets.add(target);
                startPump(client, target);
                startPump(target, client);
            } catch (IOException e) {
                if (closed) {
                    return;
                }
            }
        }
    }

    private void startPump(Socket from, Socket to) {
        Thread pump = new Thread(() -> pump(from, to), "nfr-proxy-pump");
        pump.setDaemon(true);
        pump.start();
    }

    private void pump(Socket from, Socket to) {
        try {
            InputStream in = from.getInputStream(); // NOPMD CloseResource 套接字视图，finally 里随 from 关闭
            OutputStream out = to.getOutputStream(); // NOPMD CloseResource 同上，随 to 关闭
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (oneWayDelayMillis > 0) {
                    Thread.sleep(oneWayDelayMillis);
                }
                out.write(buffer, 0, read);
                out.flush();
            }
        } catch (IOException e) {
            // 连接被任一端关闭：正常终止路径
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeQuietly(from);
            closeQuietly(to);
        }
    }

    @Override
    public void close() {
        closed = true;
        closeQuietly(server);
        synchronized (sockets) {
            for (Socket socket : sockets) { // NOPMD CloseResource 集合里的套接字在此处即被关闭
                closeQuietly(socket);
            }
            sockets.clear();
        }
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException e) {
            // 关闭失败无可恢复动作
        }
    }
}
