use prometheus_client::registry::Registry;
use prometheus_proxy_agent::{Agent, Builder, Error, Path};

fn shop(
    settings: Builder,
    orders: Registry,
    billing: Registry,
) -> Result<Agent, Error> {
    // --8<-- [start:paths]
    // Two registries, each at a path labeled with the team that reads it
    let agent = settings
        .name("shop")
        .path(Path::registry("orders_metrics", orders).label("team", "orders"))
        .path(Path::registry("billing_metrics", billing).label("team", "billing"))
        .build()?;
    // --8<-- [end:paths]
    Ok(agent)
}

#[cfg(test)]
#[test]
fn the_paths_are_ones_an_agent_serves() {
    let settings = crate::testing::settings();
    shop(settings, Registry::default(), Registry::default()).unwrap();
}
