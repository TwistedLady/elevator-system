//! elevator-console-cli entrypoint: CLI parsing and subcommand dispatch.
//! Doc comments on Cli/Command below are clap `--help` text, not free-form comments.
mod api;
mod itest;
mod monitor;
mod version;

use std::collections::hash_map::RandomState;
use std::hash::{BuildHasher, Hasher};
use std::time::{SystemTime, UNIX_EPOCH};

use clap::{Parser, Subcommand};

pub type BoxErr = Box<dyn std::error::Error + Send + Sync>;

const CLI_PASSENGER: &str = "console-cli";

#[derive(Parser)]
#[command(
    name = "elevator-console-cli",
    version = version::CONSOLE_VERSION,
    about = "Monitor elevators and send calls — entirely through the elevator HTTP API (never Kafka)"
)]
struct Cli {
    /// Base URL of the elevator-api. Everything (calls, state, status, health) goes through it.
    #[arg(
        long,
        env = "ELEVATOR_API",
        default_value = "https://localhost:48080",
        global = true
    )]
    api: String,

    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// Live TUI dashboard: Chart, Trend, and a Sim tab that runs a server-side simulation.
    Monitor,
    /// Send a single call.
    Call {
        #[arg(long)]
        elevator: String,
        #[arg(long)]
        floor: i32,
    },
    /// Trigger a server-side simulation (POST /api/simulate) and print the run id.
    Simulate,
    /// Headless one-shot check: API health + live state, writes a pass/fail log.
    Selftest {
        #[arg(long, default_value_t = 8)]
        duration: u64,
        #[arg(long, default_value = "logs/console-selftest.log")]
        log: String,
    },
    /// Automated integration test: fire calls, poll status, cross-check kubectl logs.
    Itest {
        #[arg(long, default_value_t = 20)]
        count: u64,
        #[arg(long, default_value_t = 90)]
        timeout: u64,
        #[arg(long, default_value = "logs/itest-report.json")]
        out: String,
    },
    /// Headless plain-text live view of the latest state per elevator.
    Watch {
        #[arg(long, default_value_t = 1000)]
        refresh_ms: u64,
        #[arg(long)]
        duration: Option<u64>,
    },
    /// Show the console version and check it matches the backend API version.
    Version,
}

fn main() {
    let cli = Cli::parse();
    let result = match cli.command {
        Command::Monitor => monitor::run(&cli.api),
        Command::Call { elevator, floor } => run_call(&cli.api, &elevator, floor),
        Command::Simulate => run_simulate(&cli.api),
        Command::Selftest { duration, log } => monitor::run_selftest(&cli.api, duration, &log),
        Command::Watch {
            refresh_ms,
            duration,
        } => monitor::run_watch(&cli.api, refresh_ms, duration),
        Command::Itest {
            count,
            timeout,
            out,
        } => itest::run_itest(&cli.api, count, timeout, &out, false),
        Command::Version => version::run(&cli.api),
    };
    if let Err(e) = result {
        eprintln!("error: {e}");
        std::process::exit(1);
    }
}

fn run_call(api: &str, elevator: &str, floor: i32) -> Result<(), BoxErr> {
    let agent = api::agent();
    if let Ok(cfg) = api::get_config(&agent, api) {
        cfg.validate_call(elevator, floor)?;
    }
    let token = api::get_token(&agent, api, CLI_PASSENGER)?;
    let id = new_call_id();
    api::post_call(&agent, api, &token, elevator, floor, &id, None)?;
    println!("sent call: elevator={elevator} floor={floor}");
    Ok(())
}

fn new_call_id() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    call_id(nanos, RandomState::new().build_hasher().finish())
}

fn call_id(nanos: u128, nonce: u64) -> String {
    format!("cli-{nanos:x}-{nonce:016x}")
}

fn run_simulate(api: &str) -> Result<(), BoxErr> {
    let resp = api::post_simulate(&api::agent(), api)?;
    println!(
        "simulation started: run {} — {} calls fired by the api",
        resp.run_id, resp.count
    );
    Ok(())
}

pub(crate) fn natural_key(name: &str) -> (&str, u64) {
    match name.find(|c: char| c.is_ascii_digit()) {
        Some(i) => {
            let (prefix, num) = name.split_at(i);
            (prefix, num.parse::<u64>().unwrap_or(u64::MAX))
        }
        None => (name, u64::MAX),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn v(names: &[&str]) -> Vec<String> {
        names.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn call_id_depends_on_both_time_and_nonce() {
        assert_eq!(call_id(255, 1), "cli-ff-0000000000000001");
        assert_ne!(call_id(255, 1), call_id(256, 1));
        assert_ne!(call_id(255, 1), call_id(255, 2));
    }

    #[test]
    fn new_call_ids_do_not_repeat() {
        let ids: std::collections::BTreeSet<String> = (0..1000).map(|_| new_call_id()).collect();
        assert_eq!(ids.len(), 1000);
    }

    #[test]
    fn natural_key_orders_numerically_not_lexically() {
        let mut names = v(&["e10", "e2", "e1"]);
        names.sort_by(|a, b| natural_key(a).cmp(&natural_key(b)));
        assert_eq!(names, v(&["e1", "e2", "e10"]));
    }

    #[test]
    fn natural_key_sorts_names_without_digits_last() {
        let mut names = v(&["e2", "spare", "e1"]);
        names.sort_by(|a, b| natural_key(a).cmp(&natural_key(b)));
        assert_eq!(names, v(&["e1", "e2", "spare"]));
    }

    #[test]
    fn natural_key_non_numeric_suffix_falls_back_to_max() {
        assert_eq!(natural_key("e10"), ("e", 10));
        assert_eq!(natural_key("e1a"), ("e", u64::MAX));
        assert_eq!(natural_key("lift"), ("lift", u64::MAX));
    }
}
