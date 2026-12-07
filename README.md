# Energy-Efficient VM Placement using MCDM

A Java simulation project that studies energy-aware virtual machine (VM) placement in cloud data centres. It combines multi-criteria decision making (MCDM), the Weighted Sum Model (WSM), and Particle Swarm Optimization (PSO) to rank feasible physical-machine (PM) destinations.

## Project overview

When a VM arrives, more than one physical machine may have enough capacity to host it. Choosing a host affects energy consumption, resource balance, migration overhead, overload risk, and service-level agreement (SLA) risk. This simulator filters out infeasible hosts first, then ranks the remaining candidates using a weighted multi-criteria score.

The program simulates VM arrivals and departures, host activation and sleep states, energy use, overload handling, and VM migration. It also compares the proposed decision approach with baseline and alternative weighting strategies.

## Decision criteria

The WSM placement rule considers five cost criteria:

1. **Energy** — marginal energy cost of placing the VM, including wake-up energy when a sleeping host is activated.
2. **Resource wastage** — imbalance between the remaining CPU and RAM resources.
3. **Migration** — estimated migration cost.
4. **Overload** — CPU utilisation after placement.
5. **SLA risk** — estimated risk based on recent host utilisation and the VM's past peak CPU demand.

Feasibility checks are applied before scoring. They consider CPU, RAM, bandwidth, storage, and guaranteed requested-resource shares. Lower raw cost is better; the criteria are normalised before the weighted sum is calculated.

## Methods included

- Weighted Sum Model (WSM) for ranking feasible hosts.
- Particle Swarm Optimization (PSO) for searching criterion-weight combinations.
- Equal, Entropy, and Analytic Hierarchy Process (AHP) weighting approaches.
- First-Fit and Best-Fit-Decreasing (BFD) baseline placement policies.
- Training, validation, and held-out test scenarios in the experiment workflow.
- Simulation metrics including energy (kWh), SLA-violation measure, migrations, overloads, rejected VMs, active PMs, and runtime.

## Technology

- Java (standard library only; no external dependencies)
- JDK 8 or later

## Repository files

```text
Energy-Efficient-VM-Placement/
├── FinalVmPlacement.java
├── README.md
└── .gitignore
```

## Compile

```bash
javac FinalVmPlacement.java
```

## Run the built-in tests

```bash
java FinalVmPlacement test
```

The program runs its built-in checks before an experiment. Passing this command means the included checks completed successfully in the tested environment; it does not establish performance on a real cloud deployment.

## Run a quick experiment

```bash
java FinalVmPlacement quick=1
```

This uses a reduced PSO configuration to make a shorter synthetic-workload experiment.

## Run the placement demonstration

```bash
java FinalVmPlacement demo=1
```

This prints a small simulation showing VM arrivals, placements, departures, host wake-ups/sleep transitions, and overload handling. The simulation runs in memory; it does not start real virtual machines or cloud servers.

## Optional trace input

The program can load VM trace files from a directory:

```bash
java FinalVmPlacement trace=path/to/trace-directory
```

The trace parser expects semicolon-separated files with supported column headers and units. Inspect the parser and validate the trace format before using an external dataset. Do not commit third-party trace data unless its licence permits redistribution.

## Scope and limitations

- This is a Java simulation, not a deployment or controller for a real cloud platform.
- Default workloads are synthetically generated. Trace-based experiments require compatible input files.
- Results depend on the workload, configuration, random seeds, and simulation assumptions.
- Report numerical comparisons only with the exact command, configuration, and output used to produce them.

## Academic project

B.Tech project, Computer Science and Engineering.
