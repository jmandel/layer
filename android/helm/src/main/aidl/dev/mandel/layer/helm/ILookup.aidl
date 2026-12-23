package dev.mandel.layer.helm;

interface ILookup {
    int pid();
    /** Runs one query on the database at [file], and writes what it gives, as JSON, to [to]. */
    oneway void ask(String file, String sql, String params, in ParcelFileDescriptor to);
}
