//! `sound_match full.pcm clip.pcm`: where the clip is (both 8 kHz mono s16le).
fn main() {
    let a: Vec<String> = std::env::args().collect();
    let read = |i: usize| share2stik_core::sound_match::read_pcm(std::path::Path::new(&a[i])).unwrap();
    let t = std::time::Instant::now();
    println!("{:?} in {:?}", share2stik_core::sound_match::find(&read(1), &read(2), 8000), t.elapsed());
}
