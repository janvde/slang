// let keeps the binding fixed; the list's contents remain mutable.
let numbers: List[Int] = [];
for (var i: Int = 0; i < 10; i = i + 1) {
    push(numbers, i * i);
}

let alias: List[Int] = numbers;
alias[0] = 100;
print(numbers[0]);       // 100: both names share the same list
print(pop(numbers));    // 81
print(len(alias));      // 9

var total: Int = 0;
while (len(numbers) > 0) {
    total = total + pop(numbers);
}
print(total);            // 304

// Appending after popping all elements reuses native buffer capacity.
push(numbers, 42);
print(numbers[0]);       // 42

let rows: List[List[String]] = [];
push(rows, []);
push(rows[0], "hello");
rows[0][0] = "updated";
print(pop(rows[0]));     // updated
