# Load Balancer Service

Java service that:

- Receives file-related requests from the GUI
- Implements scheduling: Round Robin, FCFS, Priority / Shortest Job Next
- Performs health checks on storage containers (`GET /health`)
- Forwards requests to storage nodes
- Introduces artificial delay (30–90 seconds)
- Logs routing decisions

**Base image:** `pedrombmachado/ntu_lubuntu:comp20081`

To be implemented.
