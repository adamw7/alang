package alang.check;

import alang.ast.Ast.Program;

/**
 * Result of a successful or failed check. {@code memory} and {@code steps} are null if there were errors.
 * {@code expressions} checks an expression written later, in the scope of a statement of the program: what a
 * debugger evaluates.
 */
public record CheckResult(Program program, MemoryReport memory, StepBound steps, Expressions expressions) {}
