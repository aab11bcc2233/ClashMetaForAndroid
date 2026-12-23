//! Settings' "LAN sharing" switch: a mixed SOCKS5/HTTP listener on
//! `0.0.0.0:2080` so other devices on the Wi-Fi can proxy through the
//! phone. Default off, and the only way to open a listener on Android —
//! `engine::strip` keeps removing the profile's own listener ports, so
//! importing a profile can never silently share the node. The profile's
//! `authentication:` and `lan-allowed-ips`/`lan-disallowed-ips` still
//! apply, taken from the parsed config at engine start.

use meow_common::{AuthConfig, Credentials, LanAcl, TcpKeepaliveConfig};
use std::collections::HashMap;
use meow_listener::MixedListener;
use meow_tunnel::Tunnel;
use std::net::SocketAddr;
use std::sync::Arc;
use tokio::net::TcpListener;
use tokio::task::JoinHandle;

/// The port Settings shows next to the phone's LAN address.
pub(crate) const LAN_SHARE_PORT: u16 = 2080;

pub(crate) struct LanShare {
    tunnel: Tunnel,
    auth: Arc<AuthConfig>,
    /// CMFA override authentication; replaces the profile auth when set.
    auth_override: Option<Arc<AuthConfig>>,
    lan_acl: Arc<LanAcl>,
    tcp_keepalive: TcpKeepaliveConfig,
    addr: SocketAddr,
    handle: Option<JoinHandle<()>>,
}

impl LanShare {
    pub(crate) fn new(
        tunnel: Tunnel,
        auth: Arc<AuthConfig>,
        lan_acl: Arc<LanAcl>,
        tcp_keepalive: TcpKeepaliveConfig,
    ) -> Self {
        Self::with_addr(
            tunnel,
            auth,
            lan_acl,
            tcp_keepalive,
            SocketAddr::from(([0, 0, 0, 0], LAN_SHARE_PORT)),
        )
    }

    fn with_addr(
        tunnel: Tunnel,
        auth: Arc<AuthConfig>,
        lan_acl: Arc<LanAcl>,
        tcp_keepalive: TcpKeepaliveConfig,
        addr: SocketAddr,
    ) -> Self {
        Self {
            tunnel,
            auth,
            auth_override: None,
            lan_acl,
            tcp_keepalive,
            addr,
            handle: None,
        }
    }

    /// Starts or stops the listener to match the switch. Binding happens
    /// before spawning so a taken port surfaces as an error the switch
    /// can report, instead of a listener that silently never came up.
    pub(crate) async fn set(&mut self, enabled: bool) -> anyhow::Result<()> {
        if enabled == self.handle.is_some() {
            return Ok(());
        }
        if !enabled {
            self.stop();
            return Ok(());
        }
        let socket = TcpListener::bind(self.addr)
            .await
            .map_err(|e| anyhow::anyhow!("LAN sharing: bind {} failed: {e}", self.addr))?;
        let bound = socket.local_addr().unwrap_or(self.addr);
        let listener = MixedListener::new(self.tunnel.clone(), bound, "lan-share".to_string())
            .with_auth(self.auth_override.clone().unwrap_or_else(|| Arc::clone(&self.auth)))
            .with_lan_acl(Arc::clone(&self.lan_acl))
            .with_tcp_keepalive(self.tcp_keepalive);
        self.handle = Some(tokio::spawn(async move {
            if let Err(e) = listener.run_on(socket).await {
                tracing::error!("LAN sharing listener error: {e}");
            }
        }));
        crate::logging::bridge_log(&format!("LAN sharing: listening on {bound}"));
        Ok(())
    }

    pub(crate) fn stop(&mut self) {
        if let Some(handle) = self.handle.take() {
            handle.abort();
            crate::logging::bridge_log("LAN sharing: listener stopped");
        }
    }
}

impl LanShare {
    /// CMFA mixed-listener control: (re)bind to `addr` with optional
    /// override authentication (`user:pass` lines; empty = profile
    /// auth), or stop when `enabled` is false. Restarting on parameter
    /// change is how allow-lan / mixed-port / bind-address /
    /// authentication overrides take effect without an engine restart.
    pub(crate) async fn set_params(
        &mut self,
        enabled: bool,
        addr: SocketAddr,
        authentication: Option<Vec<String>>,
    ) -> anyhow::Result<()> {
        self.auth_override = authentication.map(|lines| {
            let mut map = HashMap::new();
            for line in lines {
                if let Some((user, pass)) = line.split_once(':') {
                    map.insert(user.to_string(), pass.to_string());
                }
            }
            Arc::new(AuthConfig::new(
                Arc::new(Credentials::new(map)),
                self.auth.skip_prefixes.clone(),
            ))
        });
        if !enabled {
            self.stop();
            self.addr = addr;
            return Ok(());
        }
        if self.handle.is_some() && self.addr == addr {
            // Auth may have changed under a live listener: restart to
            // pick it up (MixedListener captures auth at construction).
            self.stop();
        } else if self.handle.is_some() {
            self.stop();
        }
        self.addr = addr;
        self.set(true).await
    }

    pub(crate) fn is_running(&self) -> bool {
        self.handle.is_some()
    }

    pub(crate) fn addr(&self) -> SocketAddr {
        self.addr
    }
}

/// CMFA entry: apply mixed-listener parameters to the running engine.
/// Nothing running is not an error; the adapter reapplies after load.
pub(crate) fn switch_params(
    enabled: bool,
    addr: SocketAddr,
    authentication: Option<Vec<String>>,
) -> anyhow::Result<()> {
    let mut engine = crate::ENGINE.lock();
    let Some(state) = engine.as_mut() else {
        return Ok(());
    };
    crate::get_runtime().block_on(state.lan_share.set_params(enabled, addr, authentication))
}

/// Applies Settings' "LAN sharing" switch to the running engine. Nothing
/// running is not an error: the next start reads the store.
pub(crate) fn switch(enabled: bool) -> anyhow::Result<()> {
    let mut engine = crate::ENGINE.lock();
    let Some(state) = engine.as_mut() else {
        return Ok(());
    };
    crate::get_runtime().block_on(state.lan_share.set(enabled))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_tunnel() -> Tunnel {
        Tunnel::new(Arc::new(meow_dns::Resolver::new(
            vec![],
            vec![],
            meow_common::DnsMode::Normal,
            meow_trie::DomainTrie::new(),
            false,
            false,
        )))
    }

    fn share() -> LanShare {
        LanShare::with_addr(
            test_tunnel(),
            Arc::new(AuthConfig::default()),
            Arc::new(LanAcl::default()),
            TcpKeepaliveConfig::default(),
            SocketAddr::from(([127, 0, 0, 1], 0)),
        )
    }

    #[tokio::test]
    async fn toggle_binds_and_releases_the_port() {
        let mut share = share();
        share.set(true).await.unwrap();
        // Re-applying the same position is a no-op, not a rebind.
        share.set(true).await.unwrap();
        share.set(false).await.unwrap();
        share.set(false).await.unwrap();
        // And it can come back up after stopping.
        share.set(true).await.unwrap();
        share.stop();
    }

    #[tokio::test]
    async fn a_taken_port_is_an_error_not_a_silent_no_op() {
        let held = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = held.local_addr().unwrap();
        let mut share = LanShare::with_addr(
            test_tunnel(),
            Arc::new(AuthConfig::default()),
            Arc::new(LanAcl::default()),
            TcpKeepaliveConfig::default(),
            addr,
        );
        assert!(share.set(true).await.is_err());
        assert!(share.handle.is_none());
    }
}
