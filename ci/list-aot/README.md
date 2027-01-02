# Bounded list guest compiler

For Truffle use `run --list-truffle SOURCE.atto`. It checks the source and builds
a fresh Truffle call target from the bounded list plan. The target has no fallback
to the legacy evaluator. A build without an explicit guest target is rejected.
The two explicit offline targets below are retained for compatibility.
The .ores device build and general execution route are unchanged. This is
an extension-based route. It does not enable the general Atto compiler
to lower comprehensions in arbitrary programs.

```sh
# Use a GraalVM JDK with native-image installed.
export GRAALVM_HOME=/absolute/path/to/graalvm
oreslang build --list-native input.atto ./guest-native

# Use the independent C++ frontend from atto-source.llvm PR 2574.
export ATTO_LIST_LLVM_DRIVER=/absolute/path/to/tools/list-aot/build_list_aot.py
export ATTO_LIST_FRONTEND=/absolute/path/to/list_frontend
oreslang build --list-llvm input.atto ./guest-llvm
```

Use trusted absolute tool paths. The LLVM route requires /usr/bin/python3,
LLVM 19 and cc. Both routes accept regular non-symlink inputs up to
128 KiB. They snapshot the input in a private temporary directory beside
the requested output, require a new output path and publish by hard link.
Missing tools and rejected guests fail without switching backends.

The Java profile uses the strict parser. The compiler emits straight-line
Java and LLVM IR with ordinary loops and conditionals. It does not embed
Atto source, a parser, or a guest interpreter in the generated program.
There is no implicit change to NativeBuildMode or release qualification.

Run `bash ci/list-aot/test.sh` from the repository with a GraalVM 25 JDK,
Native Image and clang installed. A JVM run alone is insufficient. The
test builds separate executables for each fixture and checks a deliberately
reversed result as a control. LC01–07 and LC11–14 are copies from
atto-lang/atto-platform-conformance@7aa8ef12ba301dc0cea49e6b370b1ff385ac61f6.

With compiled parser classes in CLASSES, compile one guest into a fresh directory.

```sh
java -cp "$CLASSES" dev.oreslang.parser.ListAot input.atto out
clang -O2 -x ir out/guest.ll -o out/llvm
javac -d out out/Guest.java
native-image --no-fallback -cp out -o out/native Guest
```

The profile requires a single public int main and a literal exit or conditional
choice of exit codes. Locals use val with int, List<int> or List<bool>.
A comprehension initializer may omit the destination type. The projection
determines the element type even when every guard fails. This does not
infer aliases or arbitrary local initializers.
Sources are homogeneous integer or Boolean lists or dependent list literals. Integer operands must
stay in a conservatively proven signed 32-bit interval. No effectful calls,
borrowed elements, arbitrary iterators, captures, escaping lists, or actor
execution are accepted. Bound the profile to 32 qualifiers per comprehension,
128 statements, 8192 aggregate element slots and 65536 generator visits.
The element-slot bound counts static sites. The Java target may allocate
temporary arrays repeatedly. These limits are compiler profile restrictions,
not language guarantees. The LLVM target assumes a 64-bit host with libc.

The list profile retains an Ast.ComprehensionExpr with head location and
ordered clause operands. Qualified calls can supply a dependent generator
source. The bound on visits includes activations of inner comprehensions.
Ordinary parser modes still refuse to hand these nodes to unprepared visitors.

Run `z3 ci/list-aot/bounds.smt2` and expect eight unsat results followed by
one sat control. These are
local mathematical obligations for initialized prefixes, filtered append,
nested cardinality, integer bounds, ordered output and reverse prefix cleanup. They do not prove that emitted
instructions refine the model, or establish general ownership safety.

Boolean projections store canonical 0 or 1 in the existing 64-bit element
slots. Loads recover a Boolean before evaluating guards. A declared
List<bool> gives an empty literal its element type. Mixed elements,
implicit integer truthiness, and arithmetic on Booleans are rejected.

Run `bash ci/list-aot/test-cli-llvm.sh "$CLASSPATH"` with the complete
launcher classpath and the LLVM tool variables above to test the real
OresMain routing. The narrower Native Image workflow invokes the same
ListBuildCommand handler directly without the full launcher dependencies.

## Generator ownership in the bounded profile

```atto
val flags = list! for x in borrow! xs, -> x > 1;
val result = list! for x in take! xs, for b in borrow! flags, when b, -> x * 2;
```

A shared generator reads a named list without consuming it. A consuming
generator transfers the named list's storage once, before testing its
length. It must be the first generator of a direct local comprehension
initializer. Nested and subsequent generators cannot move a list, even
under a false guard. Later reads of the moved binding fail, including
after a binder of the same name leaves scope. Direct borrow projections
are rejected. Element values remain scalar integers and Booleans.

These rules rely on the absence of alias creation, mutation, arbitrary
calls and suspension in this profile. They do not implement a general
borrow checker or cleanup for destructible elements. The ownership
fixture corresponds to LC28. LC15 changes only the final read.

## Compiler checks before output

The Java frontend runs the standard TypeChecker.check entry point on the
parsed program, including the ownership checker. Bounded lowering first
prepares text in memory and preserves its profile diagnostics. The public
compiler returns no generated text and creates no output directory until
both standard passes accept the program. The independent C++ driver
continues to enforce its own admission checks.

Each generator source resolves in the preceding lexical scope. Its binder
and any shared source loan remain in scope for the later qualifiers and
projection. The checker snapshots move state after evaluating the source
and rejects moves of outer owners across repeated iterations. Direct
visitor tests exercise type errors, loan escape and reads after a move
without going through the bounded emitter.

The normal parser still restricts these expressions to the list profile.
The general backend visitors, arbitrary iterators and destructible
element cleanup remain outside this change.

## Truffle checks

Run `bash ci/list-aot/test-truffle.sh` with the repository JDK and Maven.
This exercises the Truffle target on the JVM and prints the runtime name.
An optimizing runtime alone does not prove that a particular loop compiled.
Keep guest Native Image qualification separate. The Truffle command accepts
integer and Boolean list guests only. A bare empty generator literal has no
element type. Declare a typed empty list first.

## Strict single-unit build

`OresCompiler.compileForBuildStrictAtto` also lowers a direct local
`list!` initializer in an ordinary synchronous function. For example,

```atto
pub fnc squares(List<int> numbers): List<int> {
    val result = list! for x in numbers, when x > 3, -> x * x;
    return result;
}
```

The original clauses pass strict type and ownership checking. The compiler
uses the checked projection type for the new list, generates ordinary
read-only loops and guards, appends surviving values, then transfers the
completed list into the declared binding. Nested qualified generators
allocate inside the enclosing guards. The compiler checks this new program
again before tree shaking. The short form remains a direct initializer.
The standalone parser and unaudited consumers keep their existing restrictions.

This path handles scalar integer and Boolean lists in direct function-body
bindings. It rejects imports, unsupported placements and unclear numeric
widths. For equality on an integer element, a fresh, unobserved local
`List<int>` initialized with integer literals supplies an exact width for
a first read-only traversal. A runtime list parameter alone does not
establish this evidence.

Run `dev.oreslang.compiler.StrictListBuildEntryTest ci/list-aot` on the
Maven test classpath. It checks 19 conformance programs and compares the
generated loop to a hand-written loop. These are compiler checks through
tree shaking. Executable tests below the separate bounded entry point
cannot qualify runtime-input functions.
