//! Blocking HTTP client for the elevator API — the console's only path to the system (never Kafka).
//! TLS-only: verifies the api against ELEVATOR_CA (a PEM path) if set, else the CA baked in at build
//! time — so one published image/binary can trust any cluster.
use std::sync::Arc;
use std::time::Duration;

use serde::{Deserialize, Serialize};

use crate::BoxErr;

#[derive(Debug, Clone, Default, Deserialize)]
pub struct ElevatorConfig {
    #[serde(rename = "maxFloor")]
    pub max_floor: i32,
    pub elevators: Vec<String>,
}

impl ElevatorConfig {
    pub fn is_known(&self) -> bool {
        self.max_floor > 0 && !self.elevators.is_empty()
    }

    pub fn validate_call(&self, elevator: &str, floor: i32) -> Result<(), String> {
        if !self.is_known() {
            return Ok(());
        }
        if floor < 0 || floor > self.max_floor {
            return Err(format!("floor must be between 0 and {}", self.max_floor));
        }
        if !self.elevators.iter().any(|e| e == elevator) {
            return Err(format!(
                "unknown elevator '{elevator}' (allowed: {})",
                self.elevators.join(", ")
            ));
        }
        Ok(())
    }
}

pub fn config_url(api_base: &str) -> String {
    format!("{api_base}/api/config")
}

pub fn get_config(agent: &ureq::Agent, api_base: &str) -> Result<ElevatorConfig, BoxErr> {
    let body = agent.get(&config_url(api_base)).call()?.into_string()?;
    Ok(serde_json::from_str(&body)?)
}

pub fn tls_config() -> Arc<rustls::ClientConfig> {
    let mut roots = rustls::RootCertStore::empty();
    let pem: Vec<u8> = ca_pem();
    let mut reader = std::io::BufReader::new(pem.as_slice());
    for cert in rustls_pemfile::certs(&mut reader).flatten() {
        let _ = roots.add(cert);
    }
    let config = rustls::ClientConfig::builder_with_provider(Arc::new(
        rustls::crypto::ring::default_provider(),
    ))
    .with_safe_default_protocol_versions()
    .expect("rustls default protocol versions")
    .with_root_certificates(roots)
    .with_no_client_auth();
    Arc::new(config)
}

fn ca_pem() -> Vec<u8> {
    match std::env::var("ELEVATOR_CA") {
        Ok(path) if !path.trim().is_empty() => std::fs::read(&path)
            .unwrap_or_else(|e| panic!("ELEVATOR_CA={path} could not be read: {e}")),
        _ => include_bytes!("../certs/elevator-ca.crt").to_vec(),
    }
}

const DEV_CLIENT_SECRET: &str = "dev-secret";

fn client_secret(configured: Option<String>) -> String {
    configured
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| DEV_CLIENT_SECRET.to_string())
}

#[derive(Serialize)]
struct TokenRequest<'a> {
    subject: &'a str,
}

#[derive(Deserialize)]
struct TokenResponse {
    token: String,
}

fn parse_token(body: &str) -> Result<String, BoxErr> {
    serde_json::from_str::<TokenResponse>(body)
        .ok()
        .map(|r| r.token)
        .filter(|t| !t.trim().is_empty())
        .ok_or_else(|| "POST /api/token → response carries no token".into())
}

fn token_error(code: u16) -> String {
    match code {
        401 => "POST /api/token → HTTP 401 (check ELEVATOR_CLIENT_SECRET)".into(),
        _ => format!("POST /api/token → HTTP {code}"),
    }
}

pub fn get_token(agent: &ureq::Agent, api_base: &str, subject: &str) -> Result<String, BoxErr> {
    let url = format!("{api_base}/api/token");
    let secret = client_secret(std::env::var("ELEVATOR_CLIENT_SECRET").ok());
    let body = serde_json::to_string(&TokenRequest { subject })?;
    let req = agent
        .post(&url)
        .set("Content-Type", "application/json")
        .set("X-Client-Secret", &secret);
    match req.send_string(&body) {
        Ok(resp) => parse_token(&resp.into_string()?),
        Err(ureq::Error::Status(code, _)) => Err(token_error(code).into()),
        Err(e) => Err(e.into()),
    }
}

#[derive(Serialize)]
struct CallPayload<'a> {
    id: &'a str,
    #[serde(rename = "elevatorName")]
    elevator_name: &'a str,
    floor: i32,
    #[serde(rename = "passengerId", skip_serializing_if = "Option::is_none")]
    passenger_id: Option<&'a str>,
}

pub fn agent() -> ureq::Agent {
    ureq::AgentBuilder::new()
        .timeout_connect(Duration::from_secs(2))
        .timeout_read(Duration::from_secs(3))
        .tls_config(tls_config())
        .build()
}

pub fn health_url(api_base: &str) -> String {
    format!("{api_base}/actuator/health")
}

#[derive(Deserialize)]
struct VersionResp {
    version: String,
}

pub fn get_version(agent: &ureq::Agent, api_base: &str) -> Result<String, BoxErr> {
    let url = format!("{api_base}/api/version");
    let body = agent.get(&url).call()?.into_string()?;
    let resp: VersionResp = serde_json::from_str(&body)?;
    Ok(resp.version)
}

pub fn post_call(
    agent: &ureq::Agent,
    api_base: &str,
    token: &str,
    elevator: &str,
    floor: i32,
    id: &str,
    passenger: Option<&str>,
) -> Result<(), BoxErr> {
    let url = format!("{api_base}/api/call");
    let body = serde_json::to_string(&CallPayload {
        id,
        elevator_name: elevator,
        floor,
        passenger_id: passenger,
    })?;
    let req = agent
        .post(&url)
        .set("Content-Type", "application/json")
        .set("Authorization", &format!("Bearer {token}"));
    match req.send_string(&body) {
        Ok(_) => Ok(()),
        Err(ureq::Error::Status(code, _)) => Err(format!("POST /api/call → HTTP {code}").into()),
        Err(e) => Err(e.into()),
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct SimulateResponse {
    #[serde(rename = "runId")]
    pub run_id: String,
    pub count: u64,
    pub ids: Vec<String>,
}

pub fn post_simulate(agent: &ureq::Agent, api_base: &str) -> Result<SimulateResponse, BoxErr> {
    let url = format!("{api_base}/api/simulate");
    let body = agent.post(&url).call()?.into_string()?;
    Ok(serde_json::from_str(&body)?)
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct SimProgress {
    pub calls: u64,
    pub orders: u64,
    #[serde(rename = "doneCalls")]
    pub done_calls: u64,
    #[serde(rename = "firstCall")]
    pub first_call: Option<String>,
    #[serde(rename = "lastDone")]
    pub last_done: Option<String>,
}

pub fn get_progress(
    agent: &ureq::Agent,
    api_base: &str,
    run_id: &str,
    size: u64,
) -> Result<SimProgress, BoxErr> {
    let url = format!("{api_base}/api/simulate/progress?runId={run_id}&size={size}");
    let body = agent.get(&url).call()?.into_string()?;
    Ok(serde_json::from_str(&body)?)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn client_secret_prefers_the_configured_value() {
        assert_eq!(client_secret(Some("s3cret".into())), "s3cret");
    }

    #[test]
    fn client_secret_falls_back_when_unset_or_blank() {
        assert_eq!(client_secret(None), DEV_CLIENT_SECRET);
        assert_eq!(client_secret(Some("  ".into())), DEV_CLIENT_SECRET);
    }

    #[test]
    fn parse_token_reads_the_token_field() {
        let token = parse_token(r#"{"token":"abc.def.ghi","expiresInSeconds":300}"#).unwrap();
        assert_eq!(token, "abc.def.ghi");
    }

    #[test]
    fn parse_token_rejects_bad_bodies_without_echoing_them() {
        for body in ["{}", r#"{"token":""}"#, r#"{"token":["leaky"]}"#] {
            let err = parse_token(body).unwrap_err().to_string();
            assert!(err.contains("no token"));
            assert!(!err.contains("leaky"));
        }
    }

    #[test]
    fn token_error_names_the_env_var_only_for_401() {
        assert!(token_error(401).contains("ELEVATOR_CLIENT_SECRET"));
        assert_eq!(token_error(503), "POST /api/token → HTTP 503");
    }

    fn one_shot_server(response: &'static str) -> (String, std::thread::JoinHandle<String>) {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let handle = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            let mut seen = String::new();
            let mut buf = [0u8; 4096];
            while !seen.ends_with('}') {
                let n = socket.read(&mut buf).unwrap();
                if n == 0 {
                    break;
                }
                seen.push_str(&String::from_utf8_lossy(&buf[..n]));
            }
            write!(
                socket,
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{response}",
                response.len()
            )
            .unwrap();
            seen
        });
        (base, handle)
    }

    #[test]
    fn get_token_posts_the_subject_with_the_secret_header() {
        let (base, server) = one_shot_server(r#"{"token":"t1","expiresInSeconds":300}"#);
        assert_eq!(get_token(&agent(), &base, "rider").unwrap(), "t1");
        let seen = server.join().unwrap();
        assert!(seen.starts_with("POST /api/token "));
        assert!(seen.contains("X-Client-Secret: "));
        assert!(seen.ends_with(r#"{"subject":"rider"}"#));
    }

    #[test]
    fn post_call_sends_the_bearer_token() {
        let (base, server) = one_shot_server("{}");
        post_call(&agent(), &base, "t1", "e1", 3, "cli-1", None).unwrap();
        let seen = server.join().unwrap();
        assert!(seen.starts_with("POST /api/call "));
        assert!(seen.contains("Authorization: Bearer t1\r\n"));
        let expected = r#"{"id":"cli-1","elevatorName":"e1","floor":3}"#;
        assert!(seen.ends_with(expected));
    }
}
