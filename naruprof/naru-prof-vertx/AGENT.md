In this workspace, there are two folders: one containing the existing **LearnHarness** project and another containing the target architecture. There is also a file specifying the required technologies.

The objective is to transform LearnHarness into a new version that preserves its original functionality but uses a different architecture, programming language, technology stack, and project organization.

The new project will be developed using **Java and Spring Boot**, along with the technologies specified in the workspace. Most importantly, it must follow the provided **Pyramid Architecture**, which divides the system into four technology-centric modules:

1. `naruprof-naru`
2. `naru-prof-vertx`
3. `naruprof-kong`
4. `naruprof-eclipseDitto`

Each module must be capable of functioning independently, while the complete application must work through communication and integration between these four modules.

Your task is to **meticulously study** the existing LearnHarness project, the target architecture, and the required technologies to determine how this transformation should be carried out.

After completing your analysis, produce **four detailed implementation prompts**, each intended for a different AI coding agent responsible for developing one of the modules.

Each prompt must:

- Provide clear, detailed implementation instructions.
- Focus on the module's specific technology and responsibilities.
- Strictly follow the Pyramid Architecture.
- Ensure compatibility and proper communication with the other three modules.
- Help guarantee that the four independently developed modules form a fully functional application.

**Start with the NARU-centric module (`naruprof-naru`).** Pay particularly close attention to **Eclipse Ditto**, as it is expected to be the most challenging module and requires especially careful analysis and implementation instructions.

If you encounter ambiguities or need clarification, ask me questions. **Always inform me before making any major architectural or technical decision.**

Additionally, for each of the four prompts, specify exactly **what resources the corresponding agent needs access to** (for example, the original LearnHarness source code, architecture documentation, technology requirements, or other relevant files).

Your priority is to ensure that all four agents can work independently while producing modules that are architecturally consistent and fully compatible when integrated.
