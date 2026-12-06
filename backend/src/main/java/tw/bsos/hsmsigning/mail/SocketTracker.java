package tw.bsos.hsmsigning.mail;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

import javax.net.SocketFactory;
import javax.net.ssl.SSLSocketFactory;

/**
 * 記下一次寄送開過的每一個 socket（明碼與 TLS），時限到了全部關掉。關掉 socket 會讓卡住的連線、讀取或寫入立刻失敗，
 * 任何步驟都打斷得了；只關 Transport 的話，連線還沒建立完成（例如等伺服器打招呼）時不會有作用。
 * 每次寄送一個，以 Session 屬性 mail.smtp.socketFactory／mail.smtp.ssl.socketFactory 交給 Angus Mail。
 */
final class SocketTracker {
    private final List<Socket> sockets = new ArrayList<>();
    private boolean closed;

    private synchronized <S extends Socket> S track(S s) throws IOException {
        if (closed) {
            s.close();
            throw new IOException("寄送逾時，已斷線");
        }
        sockets.add(s);
        return s;
    }

    synchronized void closeAll() {
        closed = true;
        for (Socket s : sockets) {
            try {
                s.close();
            } catch (IOException ignored) {
                // 已經關了
            }
        }
    }

    SocketFactory plain() {
        SocketFactory d = SocketFactory.getDefault();
        return new SocketFactory() {
            @Override
            public Socket createSocket() throws IOException {
                return track(d.createSocket());
            }

            @Override
            public Socket createSocket(String host, int port) throws IOException {
                return track(d.createSocket(host, port));
            }

            @Override
            public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
                return track(d.createSocket(host, port, localHost, localPort));
            }

            @Override
            public Socket createSocket(InetAddress host, int port) throws IOException {
                return track(d.createSocket(host, port));
            }

            @Override
            public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
                return track(d.createSocket(address, port, localAddress, localPort));
            }
        };
    }

    SSLSocketFactory tls(SSLSocketFactory d) {
        return new SSLSocketFactory() {
            @Override
            public String[] getDefaultCipherSuites() {
                return d.getDefaultCipherSuites();
            }

            @Override
            public String[] getSupportedCipherSuites() {
                return d.getSupportedCipherSuites();
            }

            /** STARTTLS：在既有的明碼連線上疊 TLS。 */
            @Override
            public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
                return track(d.createSocket(s, host, port, autoClose));
            }

            @Override
            public Socket createSocket() throws IOException {
                return track(d.createSocket());
            }

            @Override
            public Socket createSocket(String host, int port) throws IOException {
                return track(d.createSocket(host, port));
            }

            @Override
            public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
                return track(d.createSocket(host, port, localHost, localPort));
            }

            @Override
            public Socket createSocket(InetAddress host, int port) throws IOException {
                return track(d.createSocket(host, port));
            }

            @Override
            public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
                return track(d.createSocket(address, port, localAddress, localPort));
            }
        };
    }
}
