package app.trine;
import java.io.*; import java.nio.file.*; import java.util.*; import java.util.concurrent.atomic.*;
public class T {
  static List<String> log = Collections.synchronizedList(new ArrayList<String>());
  static Helpers.Out out(final String n) { return new Helpers.Out() { public void send(String e, byte[] d) { log.add(n + ":" + e + ":" + new String(d).trim()); } }; }
  static void need(boolean b, String m) { if (!b) { System.out.println("FAIL " + m + "\n" + log); System.exit(1); } System.out.println("ok  " + m); log.clear(); }
  static boolean has(String s) { synchronized (log) { for (String l : log) if (l.contains(s)) return true; } return false; }
  static void until(String s) throws Exception { for (int i = 0; i < 400 && !has(s); i++) Thread.sleep(10); if (!has(s)) need(false, "waiting for " + s); }
  static Thread go(final Helpers h, final File dir, final String id, final String f, final Downloads.Net net) { Thread t = new Thread() { public void run() { Downloads.follow(h, dir, id, f, "Gemma 4 Mobile", "https://huggingface.co/a/b/resolve/main/" + f, out(id), net); } }; t.start(); return t; }
  public static void main(String[] a) throws Exception {
    final File dir = Files.createTempDirectory("m").toFile(); final Helpers h = new Helpers(dir, null, null);
    final AtomicInteger runs = new AtomicInteger(); final AtomicBoolean net = new AtomicBoolean(true), finish = new AtomicBoolean(), cut = new AtomicBoolean(), broken = new AtomicBoolean();
    Downloads.Net n = new Downloads.Net() { public boolean on() { return net.get(); } }; Downloads.step = 30;
    Downloads.watch = new Downloads.Watch() { public void changed() {} public void ended(String x, String p) { log.add("ended:" + x + ":" + p); } };
    Downloads.fetch = new Downloads.Fetch() { public void run(Downloads.Item it) throws Exception { runs.incrementAndGet(); if (!net.get()) throw new java.net.UnknownHostException("huggingface.co"); long i = 0; while (true) { Downloads.tell(it, "Downloading", ++i * 1000000, 2000000000L, true); Thread.sleep(10); if (it.halted) throw new EOFException("Stopped"); if (cut.getAndSet(false)) throw new java.net.UnknownHostException("huggingface.co"); if (broken.getAndSet(false)) throw new IOException("Not enough space."); if (finish.getAndSet(false)) { new File(it.folder, it.file).createNewFile(); return; } } } };
    String f = "g.gguf"; File note = new File(dir, "pending");
    Thread one = go(h, dir, "one", f, n); until("one:data"); need(Downloads.busy(dir).equals(f) && note.exists(), "runs, and leaves a note for later");
    Thread two = go(h, dir, "two", f, n); until("two:data"); need(runs.get() == 1, "a second screen follows the same download");
    go(h, dir, "x", "other.gguf", n); until("x:error:One model at a time"); need(runs.get() == 1, "another model waits its turn");
    Downloads.detach(); one.join(2000); two.join(2000); Thread.sleep(50); log.clear(); Thread.sleep(80); need(!one.isAlive() && !two.isAlive() && log.isEmpty() && Downloads.all().size() == 1, "swiped away: it goes on without a screen");
    net.set(false); cut.set(true); Thread.sleep(300); need(runs.get() == 1 && Downloads.all().get(0).what.equals("Waiting for the internet"), "no internet: it waits"); net.set(true); Thread.sleep(200); need(runs.get() == 2, "internet back: it goes on");
    Thread three = go(h, dir, "three", f, n); until("three:data"); finish.set(true); until("three:end"); three.join(2000); need(!note.exists() && Downloads.all().isEmpty(), "finished: note gone"); 
    need(!Downloads.resume(h, dir, n), "nothing left to resume"); new File(dir, f).delete();
    go(h, dir, "four", f, n); until("four:data"); Downloads.halt("four"); until("four:error:Stopped"); need(!note.exists() && !has("ended:") && Downloads.busy(dir).isEmpty() && !Downloads.resume(h, dir, n), "cancelled: not resumed, no message");
    go(h, dir, "five", f, n); until("five:data"); String id = Downloads.all().get(0).id; Downloads.halt(id); Thread six = go(h, dir, "six", f, n); until("five:error:Stopped"); until("six:data"); need(!Downloads.all().get(0).id.equals(id), "cancel in the notification, then start again");
    broken.set(true); until("six:error:Not enough space."); Thread.sleep(50); need(has("ended:Gemma 4 Mobile:Not enough") && !note.exists(), "a real problem is told and not repeated");
    Files.write(note.toPath(), (f + "\nGemma 4 Mobile\nhttps://huggingface.co/a/b/resolve/main/" + f).getBytes()); int was = runs.get(); need(Downloads.busy(dir).equals(f) && Downloads.resume(h, dir, n), "after being killed it resumes from the note"); Thread.sleep(80); need(runs.get() == was + 1, "and runs once");
    Downloads.patience = 100; net.set(false); cut.set(true); until("ended:Gemma 4 Mobile:There was no internet"); need(note.exists() && Downloads.busy(dir).equals(f), "offline too long: kept for the next start");
    Files.write(note.toPath(), (f + "\nx\nhttps://evil.example/" + f).getBytes()); need(!Downloads.resume(h, dir, n) && Downloads.busy(dir).isEmpty(), "a changed address is refused"); System.exit(0);
  }
}
