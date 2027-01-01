//! Desktop's own Jam worker and follower around a silent pretend player, plus the real relay.
//! Loopback only: no account, audio, files or YouTube.
#[allow(dead_code)]
#[path = "../../../../../../../../crates/app/src/jam_session.rs"]
mod jam_session;

use jam_session::{Admin, Event, Session, Start};
use std::{
    io::BufRead,
    sync::mpsc,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use tide_jam_lab::{
    protocol::*,
    relay,
    sync::{Action, Follower, Local},
};

const LENGTH: u64 = 200_000;
const LOADING: Duration = Duration::from_millis(300);

struct Player {
    video: String,
    generation: u64,
    loaded: Instant,
    position: u64,
    at: Instant,
    paused: bool,
}
impl Player {
    fn new() -> Self {
        let now = Instant::now();
        Self { video: String::new(), generation: 0, loaded: now, position: 0, at: now, paused: true }
    }
    fn ready(&self) -> bool {
        self.generation > 0 && self.loaded.elapsed() >= LOADING
    }
    fn position(&self) -> u64 {
        if self.paused || !self.ready() {
            return self.position;
        }
        let from = self.at.max(self.loaded + LOADING);
        (self.position + from.elapsed().as_millis() as u64).min(LENGTH)
    }
    fn set(&mut self, position: u64, paused: bool) {
        self.position = position;
        self.at = Instant::now();
        self.paused = paused;
    }
    fn load(&mut self, video: &VideoId, generation: u64) {
        self.video = video.as_str().into();
        self.generation = generation;
        self.loaded = Instant::now();
        self.set(0, false);
    }
    fn report(&self, queue: usize, people: usize) {
        let wall = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_millis();
        println!("state {wall} {} {} {} {} {} {queue} {people}", self.video, self.generation, self.position(), !self.paused, self.ready());
    }
}
fn commands() -> mpsc::Receiver<String> {
    let (send, receive) = mpsc::channel();
    std::thread::spawn(move || {
        for line in std::io::stdin().lock().lines().map_while(Result::ok) {
            if send.send(line).is_err() {
                return;
            }
        }
        // The test is gone, and so must this be.
        let _ = send.send("quit".into());
    });
    receive
}
fn finish(session: Session) {
    session.cancel();
    drop(session);
    println!("done");
}
fn host(endpoint: &str, ids: &[String]) {
    let mut queue: Vec<VideoId> = ids.iter().map(|id| VideoId::parse(id).unwrap()).collect();
    let (mut player, mut index, mut accepted, mut skipped, mut people) = (Player::new(), 0, 0, 0, 0);
    let mut code = String::new();
    player.load(&queue[0], 1);
    let timeline = |player: &Player, queue: &[VideoId], index: usize| Timeline {
        revision: 1,
        play_id: player.generation,
        queue: queue[index..].to_vec(),
        index: 0,
        position_ms: player.position(),
        paused: player.paused,
        loading: !player.ready(),
    };
    let session = Session::start(Start::HostCode { endpoint: endpoint.into(), timeline: timeline(&player, &queue, 0) }).unwrap();
    let input = commands();
    loop {
        let mut next = false;
        for line in input.try_iter() {
            match line.split_once(' ').unwrap_or((&line, "")) {
                ("pause", _) => player.set(player.position(), true),
                ("resume", _) => player.set(player.position(), false),
                ("seek", to) => player.set(to.parse().unwrap(), player.paused),
                ("next", _) => next = true,
                ("remove", id) => assert!(session.admin(Admin::Remove(id.parse().unwrap()))),
                _ => return finish(session),
            }
        }
        match session.take_event() {
            Some(Event::Hosting { invite_code, members, requests, skip, .. }) => {
                people = members.len();
                if code != *invite_code {
                    code = invite_code.to_string();
                    println!("code {code}");
                }
                for request in requests {
                    if request.id > accepted {
                        accepted = request.id;
                        queue.push(request.video);
                    }
                    session.admin(Admin::Acknowledge(request.id));
                }
                if let Some(skip) = skip {
                    if skip.play_id != skipped && skip.matches(&timeline(&player, &queue, index)) {
                        skipped = skip.play_id;
                        next = true;
                    }
                }
            }
            Some(Event::Problem { message, .. }) => println!("problem {message}"),
            _ => {}
        }
        if next && index + 1 < queue.len() {
            index += 1;
            player.load(&queue[index], player.generation + 1);
        }
        session.publish(timeline(&player, &queue, index));
        player.report(queue.len() - index, people);
        std::thread::sleep(Duration::from_millis(100));
    }
}
fn guest() {
    let input = commands();
    let code = input.recv().unwrap();
    let session = Session::start(Start::GuestCode { code: code.into() }).unwrap();
    let (mut player, mut follower, began) = (Player::new(), Follower::default(), Instant::now());
    let mut seen: Option<(View, u64, Instant)> = None;
    loop {
        for line in input.try_iter() {
            match line.split_once(' ').unwrap_or((&line, "")) {
                ("song", id) => assert!(session.enqueue(VideoId::parse(id).unwrap())),
                ("skip", _) => {
                    let now = seen.as_ref().unwrap().0.timeline.as_ref().unwrap();
                    assert!(session.request_skip(Skip { play_id: now.play_id, video: now.queue[now.index].clone() }));
                }
                _ => return finish(session),
            }
        }
        if let Some(notice) = session.take_notice() {
            println!("notice {notice}");
        }
        match session.take_event() {
            Some(Event::View { view, rtt_ms, received, .. }) => seen = Some((view, rtt_ms, received)),
            Some(Event::Problem { message, terminal }) => {
                println!("problem {message}");
                if terminal {
                    player.set(player.position(), true);
                    seen = None;
                }
            }
            _ => {}
        }
        if let Some((view, rtt, received)) = &seen {
            let mut view = view.clone();
            view.age_ms += received.elapsed().as_millis() as u64;
            let local = Local {
                generation: player.generation,
                position_ms: player.position(),
                duration_ms: LENGTH,
                paused: player.paused,
                ready: player.ready(),
            };
            for action in follower.decide(&view, *rtt, &local, began.elapsed().as_millis() as u64).unwrap() {
                match action {
                    Action::Load { video, generation } => player.load(&video, generation),
                    Action::Pause(paused) => player.set(player.position(), paused),
                    Action::Seek(to) => player.set(to, player.paused),
                }
            }
            player.report(view.timeline.map_or(0, |t| t.queue.len()), view.members);
        }
        std::thread::sleep(Duration::from_millis(100));
    }
}
fn serve(shared: bool) {
    tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap().block_on(async {
        let listener = tokio::net::TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        println!("port {}", listener.local_addr().unwrap().port());
        let (_stop, receiver) = tokio::sync::watch::channel(false);
        if shared {
            relay::serve_shared(listener, receiver, relay::SharedRelay::new(SHARED_RELAY).unwrap()).await.unwrap();
        } else {
            relay::serve(listener, receiver).await.unwrap();
        }
    });
}
fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    match args[0].as_str() {
        "relay" => serve(false),
        "shared-relay" => serve(true),
        "host" => host(&args[1], &args[2..]),
        _ => guest(),
    }
}
