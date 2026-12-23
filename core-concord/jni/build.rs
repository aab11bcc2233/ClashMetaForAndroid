fn main() {
    // The Gradle cargo task points this at the xtask dist output holding
    // libconcord.so, which the glue links against (DT_NEEDED at runtime).
    println!("cargo:rerun-if-env-changed=CONCORD_LIB_DIR");
    if let Ok(dir) = std::env::var("CONCORD_LIB_DIR") {
        println!("cargo:rustc-link-search=native={dir}");
    }
}
