//! Generation tokens for detecting stale asynchronous network results.
//! This does not cancel sockets; transport must stop them independently.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Ticket { generation: u64, handle: u64 }
impl Ticket { pub fn handle(self) -> u64 { self.handle } }

#[derive(Debug, Default)]
pub struct NetworkGate { generation: u64, handle: Option<u64>, exhausted: bool }
impl NetworkGate {
    /// Every update invalidates outstanding tickets, even if the same handle
    /// is later reused by Android. Exhaustion permanently fails closed.
    pub fn replace(&mut self, handle: Option<u64>) {
        match self.generation.checked_add(1) {
            Some(g) if !self.exhausted => {
                self.generation = g;
                self.handle = handle.filter(|h| *h != 0);
            }
            _ => { self.exhausted = true; self.handle = None; }
        }
    }
    pub fn ticket(&self) -> Option<Ticket> {
        Some(Ticket { generation: self.generation, handle: self.handle? })
    }
    pub fn accepts(&self, t: Ticket) -> bool {
        self.ticket() == Some(t)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn rejects_stale_and_reused_handles() {
        let mut g = NetworkGate::default();
        assert!(g.ticket().is_none());
        g.replace(Some(42));
        let t = g.ticket().unwrap();
        assert_eq!(t.handle(), 42);
        assert!(g.accepts(t));
        g.replace(None);
        assert!(!g.accepts(t));
        g.replace(Some(42));
        assert!(!g.accepts(t));
        assert!(g.accepts(g.ticket().unwrap()));
        g.replace(Some(0));
        assert!(g.ticket().is_none());
    }
    #[test] fn generation_exhaustion_fails_closed() {
        let mut g = NetworkGate { generation: u64::MAX, handle: Some(1), exhausted: false };
        g.replace(Some(2));
        assert!(g.ticket().is_none());
        g.replace(Some(3));
        assert!(g.ticket().is_none());
    }
}
