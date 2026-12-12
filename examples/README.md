# Examples

## guarded-program.json — create a Google Keep note

A guarded program that opens Google Keep, creates a note titled
"Hello from RekanBridge", verifies the title is on screen, and returns to
the note list. Guards (`expect` / `expect_after`) make each step check the
screen before acting, so a changed UI stops the program instead of tapping
blindly.

Run it (with a control session active on the phone):

```bash
./rb3 program examples/guarded-program.json --save-trajectory traj.json
```

Then compile the successful run into a reusable, parameterized skill
(steps 3 and 4 are the title/body inputs):

```bash
./rb3 skill compile --name create-keep-note --from traj.json --param 3:title --param 4:body
./rb3 skill replay create-keep-note --arg title=Shopping --arg body="Milk, eggs"
```

Notes:

- The labels (`"Search your notes"`, `"Take a note"`, `"Title"`, `"Note"`)
  are Google Keep's English UI labels. If your phone displays another
  language, run `./rb3 snap` inside Keep and adjust the labels to match.
- The first `key back` closes the keyboard; the second leaves the editor
  (Keep saves automatically). That is why there are two.
- On failure, the result names the failed step and includes the screen
  delta plus a cropped screenshot (`shot_on_fail: "crop"`). See
  [../docs/troubleshooting.md](../docs/troubleshooting.md).
