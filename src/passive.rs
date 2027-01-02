//! Pure passive Android-counter arithmetic. No timing source, sockets or state handles.
#[derive(Clone,Copy,Debug,PartialEq)]
pub enum Reading {
    Reset, Baseline, Hold,
    Rate { down_bps:f64, up_bps:f64 },
    Offline, Unsupported,
}

pub fn sample(valid_route:bool, online:bool, vpn:bool, same_route:bool,
              rx:i64, tx:i64, now:i64, last_rx:i64, last_tx:i64, last_ms:i64) -> Reading {
    if !valid_route || now < 0 { return Reading::Reset; }
    if !online { return Reading::Offline; }
    if rx < 0 || tx < 0 { return Reading::Unsupported; }
    if !same_route || last_rx < 0 || last_tx < 0 || last_ms < 0 ||
        now < last_ms || rx < last_rx || tx < last_tx { return Reading::Baseline; }
    let elapsed = now - last_ms;
    if elapsed < 500 { return Reading::Hold; }
    let seconds = elapsed as f64 / 1000.0;
    let share = if vpn { 0.5 } else { 1.0 };
    Reading::Rate {
        down_bps: (rx - last_rx) as f64 * 8.0 / seconds * share,
        up_bps: (tx - last_tx) as f64 * 8.0 / seconds * share,
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn reset_and_missing_precedence() {
        assert_eq!(sample(false,false,false,false,-1,-1,0,0,0,0),Reading::Reset);
        assert_eq!(sample(true,false,false,false,-1,-1,0,0,0,0),Reading::Offline);
        assert_eq!(sample(true,true,false,false,-1,0,0,0,0,0),Reading::Unsupported);
        assert_eq!(sample(true,true,false,false,0,0,-1,0,0,0),Reading::Reset);
    }
    #[test] fn baseline_and_rollback() {
        for (same,rx,tx,now,lr,lt,lm) in [(false,10,10,1000,1,1,0),
            (true,0,10,1000,1,1,0),(true,10,0,1000,1,1,0),
            (true,10,10,0,1,1,1),(true,10,10,1000,-1,1,0),
            (true,10,10,1000,1,1,-1)] {
            assert_eq!(sample(true,true,false,same,rx,tx,now,lr,lt,lm),Reading::Baseline);
        }
    }
    #[test] fn elapsed_and_vpn() {
        assert_eq!(sample(true,true,false,true,1000,2000,499,0,0,0),Reading::Hold);
        assert_eq!(sample(true,true,false,true,1000,2000,500,0,0,0),Reading::Rate{down_bps:16000.0,up_bps:32000.0});
        assert_eq!(sample(true,true,true,true,1000,2000,1000,0,0,0),Reading::Rate{down_bps:4000.0,up_bps:8000.0});
    }
    #[test] fn extremes_finite_and_nonnegative() {
        for elapsed in [500, 501, 1000, i64::MAX] {
            let Reading::Rate{down_bps,up_bps}=sample(true,true,false,true,i64::MAX,0,elapsed,0,0,0) else { panic!("rate"); };
            assert!(down_bps.is_finite() && down_bps>=0.0 && up_bps==0.0);
        }
    }
}
