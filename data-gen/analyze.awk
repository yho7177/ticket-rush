# samples.tsv에서 reservationStep 구간의 초당 속도·카운터 증가량을 낸다
BEGIN { FS = "\t" }
{ gsub(/\\t/, "\t"); n = split($0, f, "\t") }
f[2] == "reservationStep" {
  if (seen) { dt = f[1] - t; if (dt > 0) printf "%4ds %7d rows  %5.0f rows/s  bp_reads/s %6.0f  log_fsync/s %5.0f  data_fsync/s %5.0f  pages_flushed/s %5.0f\n", f[1], f[3], (f[3]-w)/dt, (f[4]-r)/dt, (f[8]-lf)/dt, (f[9]-df)/dt, (f[10]-pf)/dt }
  else { r0 = f[4]; lf0 = f[8]; df0 = f[9]; w0 = f[3] }
  seen = 1; t = f[1]; w = f[3]; r = f[4]; lf = f[8]; df = f[9]; pf = f[10]; rl = f[4]; lfl = f[8]; dfl = f[9]; wl = f[3]
}
END { if (wl > w0) printf "합계(구간): rows %d, 행당 bp_reads %.2f, 행당 log_fsync %.3f, 행당 data_fsync %.3f\n", wl-w0, (rl-r0)/(wl-w0), (lfl-lf0)/(wl-w0), (dfl-df0)/(wl-w0) }
