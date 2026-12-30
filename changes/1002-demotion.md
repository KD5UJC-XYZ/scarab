### Fixed (the demotion of a hot peer, #1002)

- A demotion decided while the node waits for the peer's answer about an intersection, the first of the session or a
  later one, or while it is busy with an earlier header, no longer asks that peer for more headers, whose answer at the
  tip could take until the next block, or until the demotion's time limit closed the connection. All reference builds
  read the stop before they choose the next request.
- A demotion that finds the node looking for a new intersection, which the peer then says there is none of, ends the hot
  mini-protocols and keeps the connection. The node ended ChainSync a second time, which closed the connection as failed.
- When a demotion reaches its time limit, the log says so: `the hot mini-protocols did not end within the demotion's time
  limit`. It said that ChainSync had timed out, whichever mini-protocol had not ended.
