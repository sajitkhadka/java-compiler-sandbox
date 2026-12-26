// Programs offered in the Examples menu. Every one must compile and run on Java 21 within the sandbox limits.
// String.raw keeps Java escapes such as \n intact; avoid backticks and "${" in the Java code.
window.JAVA_EXAMPLES = [
    {
        id: "hello",
        name: "Hello, World",
        code: String.raw`public class Main {
    public static void main(String[] args) {
        System.out.println("Hello, World!");
    }
}
`
    },
    {
        id: "stdin",
        name: "Reading input",
        stdin: "Ada Lovelace\n3 4 5\n",
        code: String.raw`import java.util.Scanner;

public class Main {
    public static void main(String[] args) {
        // Type the program's input in the Input box.
        Scanner in = new Scanner(System.in);
        String name = in.nextLine();
        int sum = 0;
        while (in.hasNextInt()) {
            sum += in.nextInt();
        }
        System.out.println("Hello, " + name + "! Your numbers add up to " + sum);
    }
}
`
    },
    {
        id: "records",
        name: "Records and pattern matching",
        code: String.raw`import java.util.List;

public class Main {
    sealed interface Shape permits Circle, Rectangle {}
    record Circle(double radius) implements Shape {}
    record Rectangle(double width, double height) implements Shape {}

    static double area(Shape shape) {
        // The compiler checks that every permitted type is covered.
        return switch (shape) {
            case Circle(double r) -> Math.PI * r * r;
            case Rectangle(double w, double h) -> w * h;
        };
    }

    public static void main(String[] args) {
        for (Shape shape : List.of(new Circle(1.5), new Rectangle(3, 4))) {
            System.out.printf("%s has area %.2f%n", shape, area(shape));
        }
    }
}
`
    },
    {
        id: "streams",
        name: "Streams and grouping",
        code: String.raw`import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

public class Main {
    public static void main(String[] args) {
        String text = "the quick brown fox jumps over the lazy dog while the cat naps";

        Map<Integer, Long> wordsByLength = Arrays.stream(text.split(" "))
                .collect(Collectors.groupingBy(String::length, TreeMap::new, Collectors.counting()));

        wordsByLength.forEach((length, count) ->
                System.out.println(length + " letters: " + "#".repeat(count.intValue())));
    }
}
`
    },
    {
        id: "generics",
        name: "Generic binary search",
        code: String.raw`import java.util.List;

public class Main {
    static <T extends Comparable<? super T>> int indexOf(List<T> sorted, T target) {
        int low = 0;
        int high = sorted.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int order = sorted.get(mid).compareTo(target);
            if (order == 0) {
                return mid;
            } else if (order < 0) {
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return -1;
    }

    public static void main(String[] args) {
        System.out.println(indexOf(List.of(2, 3, 5, 7, 11, 13), 11));
        System.out.println(indexOf(List.of("ant", "bee", "cat"), "dog"));
    }
}
`
    },
    {
        id: "threads",
        name: "Virtual threads",
        code: String.raw`import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class Main {
    public static void main(String[] args) {
        AtomicInteger finished = new AtomicInteger();
        long start = System.nanoTime();

        // close() at the end of the try block waits for every task.
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 1_000; i++) {
                executor.submit(() -> {
                    Thread.sleep(Duration.ofMillis(200));
                    return finished.incrementAndGet();
                });
            }
        }

        long millis = (System.nanoTime() - start) / 1_000_000;
        System.out.println(finished + " tasks slept 200 ms each, all done in " + millis + " ms");
    }
}
`
    },
    {
        id: "colors",
        name: "Colored output",
        code: String.raw`public class Main {
    public static void main(String[] args) {
        String[] names = {"red", "green", "yellow", "blue", "magenta", "cyan"};
        for (int i = 0; i < names.length; i++) {
            // ANSI escape codes: 31-36 set the text color, 1 is bold, 0 resets.
            System.out.println("\u001B[" + (31 + i) + "m" + names[i] + "\u001B[0m  \u001B[1;" + (31 + i) + "mbold " + names[i] + "\u001B[0m");
        }
    }
}
`
    },
    {
        id: "exception",
        name: "Stack trace",
        fails: true,
        code: String.raw`import java.util.Map;

public class Main {
    static int priceOf(Map<String, Integer> prices, String item) {
        // Unboxing null throws. Click a line number in the stack trace to jump to it.
        return prices.get(item);
    }

    public static void main(String[] args) {
        Map<String, Integer> prices = Map.of("tea", 3, "coffee", 4);
        System.out.println("tea costs " + priceOf(prices, "tea"));
        System.out.println("cake costs " + priceOf(prices, "cake"));
    }
}
`
    }
];
