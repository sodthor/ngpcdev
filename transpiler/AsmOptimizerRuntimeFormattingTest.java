public final class AsmOptimizerRuntimeFormattingTest {
    public static void main(String[] args) {
        String[][] cases={{"\tld (xiy+), xbc","\tld\t(xiy+),xbc"},
            {"  and izh, 0x1F ; keep comment spaces","\tand\tizh,0x1F\t; keep comment spaces"},
            {"Loop: ld a, 1","Loop:\tld\ta,1"},
            {"\tret","\tret"},{"\tdb \"a, b\"","\tdb \"a, b\""},
            {"; comment, unchanged","; comment, unchanged"}};
        for(String[] pair:cases) {
            String result=AsmOptimizerRuntime.formatOutputLine(pair[0]);
            if(!result.equals(pair[1])||!AsmOptimizerRuntime.formatOutputLine(result).equals(result))
                throw new AssertionError(result);
        }
        System.out.println("AsmOptimizerRuntimeFormattingTest: PASS");
    }
}
