# car_link: one TCP connection to a Windows adb forward (127.0.0.1:<Port>), piped over this
# process's stdin/stdout. Started per connection by wslfwd.js (WSL can't reach Windows' localhost).
param([int]$Port)
$c = [System.Net.Sockets.TcpClient]::new('127.0.0.1', $Port)
$c.NoDelay = $true
$ns = $c.GetStream()
$in = [Console]::OpenStandardInput(); $out = [Console]::OpenStandardOutput()
$up = $in.CopyToAsync($ns, 65536); $down = $ns.CopyToAsync($out, 65536)
$null = [System.Threading.Tasks.Task]::WaitAny(@($up, $down))
$c.Close()
