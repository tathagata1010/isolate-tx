# Record the README demo GIF with VHS (https://github.com/charmbracelet/vhs):
#   java -jar isolate-server/target/isolate-server.jar --data memory --effect issue-refund=http://127.0.0.1:7099/refund &
#   python tools/webhook-echo.py &
#   vhs docs/launch/demo.tape
Output docs/launch/demo.gif
Set FontSize 18
Set Width 1100
Set Height 520
Set Theme "Catppuccin Mocha"
Set TypingSpeed 40ms

Type "# Two agents, one $100 budget, each approves a $70 refund"
Enter
Sleep 1s
Type "python clients/python/examples/refund_race.py"
Enter
Sleep 6s
Type "curl -s localhost:7070/metrics | grep -E 'isolate_(commits|retries|aborts)_total' | grep -v ' 0$'"
Enter
Sleep 4s
