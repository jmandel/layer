# Readium 3.1.1 Publication.ServicesBuilder keys its seven factories by Class.simpleName.
# R8 merged SearchService into lc.k, shadowing PositionsService (ic.k) even for PDF.
# Preserve only the service interface identities. Implementations and members can shrink.
-keep interface org.readium.r2.shared.publication.services.** extends org.readium.r2.shared.publication.Publication$Service
