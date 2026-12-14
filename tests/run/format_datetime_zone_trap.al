fn main() {
    print(format_datetime(253402300799, "UTC"));
    print(format_datetime(253402297199, "Europe/Warsaw"));
    print(format_datetime(253402300799, "Europe/Warsaw"));
}
