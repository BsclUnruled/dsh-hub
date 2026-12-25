package libtailscale

import (
	"context"
	"io"
	"log"
	"net"
	"net/netip"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/ipn/ipnlocal"
	"tailscale.com/wgengine/netstack"
)

var (
	appNetstack      atomic.Pointer[netstack.Impl]
	appLocalBackend  atomic.Pointer[ipnlocal.LocalBackend]
	socksMu     sync.Mutex
	socksLn     net.Listener
	socksPort   int32
)

func isTailnetIP(ip netip.Addr) bool {
	if !ip.IsValid() {
		return false
	}
	if ip.Is4() {
		return netip.MustParsePrefix("100.64.0.0/10").Contains(ip)
	}
	pfx, err := netip.ParsePrefix("fd7a:115c:a1e0::/48")
	return err == nil && pfx.Contains(ip)
}

// StartLocalSocksProxy starts (once) a loopback SOCKS5 proxy on 127.0.0.1 that dials
// tailnet destinations through the userspace netstack stack (no Android TUN / VpnService).
// Non-tailnet destinations are dialed directly. Safe to call repeatedly.
func (a *App) StartLocalSocksProxy() (int32, error) {
	socksMu.Lock()
	defer socksMu.Unlock()
	if socksLn != nil && socksPort > 0 {
		return socksPort, nil
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	tcpAddr, ok := ln.Addr().(*net.TCPAddr)
	if !ok {
		ln.Close()
		return 0, &net.AddrError{Err: "unexpected listener address type", Addr: ln.Addr().String()}
	}
	socksLn = ln
	socksPort = int32(tcpAddr.Port)
	log.Printf("libtailscale: userspace SOCKS5 proxy listening on 127.0.0.1:%d", socksPort)
	go runSocksAcceptLoop(ln)
	return socksPort, nil
}

func runSocksAcceptLoop(ln net.Listener) {
	for {
		conn, err := ln.Accept()
		if err != nil {
			log.Printf("libtailscale: SOCKS5 accept stopped: %v", err)
			return
		}
		go handleSocksClient(conn)
	}
}

func socksReply(conn net.Conn, rep byte) {
	_, _ = conn.Write([]byte{0x05, rep, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
}

func handleSocksClient(client net.Conn) {
	defer client.Close()
	_ = client.SetDeadline(time.Now().Add(20 * time.Second))

	head := make([]byte, 2)
	if _, err := io.ReadFull(client, head); err != nil || head[0] != 0x05 {
		return
	}
	methods := make([]byte, int(head[1]))
	if _, err := io.ReadFull(client, methods); err != nil {
		return
	}
	// No-auth method 0x00
	if _, err := client.Write([]byte{0x05, 0x00}); err != nil {
		return
	}

	req := make([]byte, 4)
	if _, err := io.ReadFull(client, req); err != nil || req[0] != 0x05 {
		return
	}
	if req[1] != 0x01 { // only CONNECT supported
		socksReply(client, 0x07)
		return
	}

	var host string
	switch req[3] {
	case 0x01:
		b := make([]byte, 4)
		if _, err := io.ReadFull(client, b); err != nil {
			return
		}
		host = netip.AddrFrom4([4]byte{b[0], b[1], b[2], b[3]}).String()
	case 0x04:
		b := make([]byte, 16)
		if _, err := io.ReadFull(client, b); err != nil {
			return
		}
		var arr [16]byte
		copy(arr[:], b)
		host = netip.AddrFrom16(arr).String()
	case 0x03:
		lb := make([]byte, 1)
		if _, err := io.ReadFull(client, lb); err != nil || lb[0] == 0 {
			return
		}
		db := make([]byte, int(lb[0]))
		if _, err := io.ReadFull(client, db); err != nil {
			return
		}
		host = string(db)
	default:
		socksReply(client, 0x08)
		return
	}

	pb := make([]byte, 2)
	if _, err := io.ReadFull(client, pb); err != nil {
		return
	}
	port := int(pb[0])<<8 | int(pb[1])

	remote, err := dialViaUserspace(host, port)
	if err != nil {
		log.Printf("libtailscale: SOCKS5 dial %s:%d failed: %v", host, port, err)
		socksReply(client, 0x05)
		return
	}

	// Clear handshake deadline before long-lived bidirectional streaming (WebSocket etc.).
	_ = client.SetDeadline(time.Time{})
	if err := socksReplyRaw(client); err != nil {
		remote.Close()
		return
	}

	var once sync.Once
	closeBoth := func() {
		once.Do(func() {
			_ = client.Close()
			_ = remote.Close()
		})
	}
	go func() {
		defer closeBoth()
		_, _ = io.Copy(remote, client)
	}()
	defer closeBoth()
	_, _ = io.Copy(client, remote)
}

func socksReplyRaw(conn net.Conn) error {
	_, err := conn.Write([]byte{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
	return err
}

func dialViaUserspace(host string, port int) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()

	dialNetstack := func(ip netip.Addr) (net.Conn, error) {
		ns := appNetstack.Load()
		if ns == nil {
			return nil, &net.AddrError{Err: "tailscale netstack not ready", Addr: ip.String()}
		}
		dst := netip.AddrPortFrom(ip, uint16(port))
		var src netip.Addr
		if lb := appLocalBackend.Load(); lb != nil {
			if nm := lb.NetMapNoPeers(); nm != nil {
				for _, addr := range nm.GetAddresses().All() {
					a := addr.Addr()
					if (a.Is6() && dst.Addr().Is6()) || (a.Is4() && dst.Addr().Is4()) {
						src = a
						break
					}
				}
			}
		}
		if src.IsValid() {
			c, err := ns.DialContextTCPWithBind(ctx, src, dst)
			if err != nil {
				return nil, err
			}
			return c, nil
		}
		c, err := ns.DialContextTCP(ctx, dst)
		if err != nil {
			return nil, err
		}
		return c, nil
	}

	if ip, err := netip.ParseAddr(host); err == nil {
		if isTailnetIP(ip) {
			return dialNetstack(ip)
		}
	} else {
		// Domain name: resolve and use netstack if it resolves to a tailnet IP (e.g. MagicDNS).
		ips, rerr := net.DefaultResolver.LookupIPAddr(ctx, host)
		if rerr == nil {
			for _, a := range ips {
				if ip, ok := netip.AddrFromSlice(a.IP); ok {
					if isTailnetIP(ip) {
						if c, derr := dialNetstack(ip); derr == nil {
							return c, nil
						}
						break
					}
				}
			}
		}
	}

	d := net.Dialer{Timeout: 12 * time.Second}
	return d.DialContext(ctx, "tcp", net.JoinHostPort(host, strconv.Itoa(port)))
}
